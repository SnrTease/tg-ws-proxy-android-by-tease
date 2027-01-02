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

    private val PHONE_NUMBER_RE = Regex("""^\d{7,15}$""")

    private val RESOLVE_VALUE_PARAMS = listOf(
        "start",
        "startapp",
        "startattach",
        "startgroup",
        "startchannel",
        "admin",
        "attach",
        "game",
        "thread",
        "topic",
        "comment",
        "text",
        "appname",
        "mode",
        "t",
    )

    private val RESOLVE_FLAG_PARAMS = listOf(
        "single",
        "boost",
        "voicechat",
        "livestream",
        "videochat",
        "profile",
        "direct",
    )

    fun isTelegramShortHost(host: String?): Boolean =
        host != null && host.trimEnd('.').lowercase() in TELEGRAM_HOSTS

    fun toTgUri(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return null
        val uri = parseUriLenient(trimmed) ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme == "tg") return trimmed
        if (scheme != "http" && scheme != "https") return null
        if (!isTelegramShortHost(uri.host)) return null

        val rawPath = uri.rawPath.orEmpty().trim('/')
        val queryParams = parseQuery(uri.rawQuery)
        if (rawPath.isEmpty()) return null

        val segments = rawPath.split('/').filter { it.isNotEmpty() }.map(::decodePath)
        if (segments.isEmpty()) return null

        val first = segments[0]
        val firstLower = first.lowercase()

        // Phone number links (t.me/+79991234567) vs invite links (t.me/+AbCdEf123)
        if (first.startsWith("+") && first.length > 1) {
            val rest = first.substring(1)
            val normalizedPhone = rest.replace("-", "").replace(" ", "")
            return if (PHONE_NUMBER_RE.matches(normalizedPhone)) {
                "tg://resolve?phone=${encode(normalizedPhone)}"
            } else {
                "tg://join?invite=${encode(rest)}"
            }
        }
        if (firstLower == "joinchat" && segments.size >= 2) {
            return "tg://join?invite=${encode(segments[1])}"
        }

        // Proxy / SOCKS links
        if (firstLower == "proxy" || firstLower == "socks") {
            val q = uri.rawQuery.orEmpty()
            return if (q.isNotEmpty()) "tg://$firstLower?$q" else "tg://$firstLower"
        }

        // Stickers / Emoji / Chat folders / Themes / Backgrounds / Language / Giftcode / Invoice
        if ((firstLower == "addstickers" || firstLower == "addemoji") && segments.size >= 2) {
            return "tg://$firstLower?set=${encode(segments[1])}"
        }
        if (firstLower == "addlist" && segments.size >= 2) {
            return "tg://addlist?slug=${encode(segments[1])}"
        }
        if (firstLower == "addtheme" && segments.size >= 2) {
            return "tg://addtheme?slug=${encode(segments[1])}"
        }
        if (firstLower == "bg" && segments.size >= 2) {
            return "tg://bg?slug=${encode(segments[1])}"
        }
        if (firstLower == "setlanguage" && segments.size >= 2) {
            return "tg://setlanguage?lang=${encode(segments[1])}"
        }
        if (firstLower == "giftcode" && segments.size >= 2) {
            return "tg://giftcode?slug=${encode(segments[1])}"
        }
        if (firstLower == "invoice" && segments.size >= 2) {
            return "tg://invoice?slug=${encode(segments[1])}"
        }

        // Share link: t.me/share/url?url=...&text=...
        if (firstLower == "share") {
            val out = ArrayList<String>()
            queryParams["url"]?.let { out.add("url=${encode(it)}") }
            queryParams["text"]?.let { out.add("text=${encode(it)}") }
            return if (out.isNotEmpty()) "tg://msg_url?${out.joinToString("&")}" else null
        }

        // Private channel/supergroup post or forum topic:
        // t.me/c/CHANNEL_ID/POST_ID  or  t.me/c/CHANNEL_ID/TOPIC_ID/POST_ID
        if (firstLower == "c" && segments.size >= 3) {
            val out = mutableListOf("channel=${encode(segments[1])}")
            val seg2 = segments[2]
            val seg3 = segments.getOrNull(3)
            if (seg3 != null && seg2.all(Char::isDigit) && seg3.all(Char::isDigit)) {
                out.add("thread=${encode(seg2)}")
                out.add("post=${encode(seg3)}")
            } else {
                out.add("post=${encode(seg2)}")
                appendIfPresent(out, queryParams, "thread")
            }
            appendIfPresent(out, queryParams, "comment")
            appendIfPresent(out, queryParams, "t")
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

        // Public preview: t.me/s/USERNAME[/POST_ID | /TOPIC_ID/POST_ID]
        val domain: String
        val second: String?
        val third: String?
        if (firstLower == "s" && segments.size >= 2) {
            domain = segments[1]
            second = segments.getOrNull(2)
            third = segments.getOrNull(3)
        } else if (firstLower == "s") {
            return null
        } else {
            domain = first
            second = segments.getOrNull(1)
            third = segments.getOrNull(2)
        }

        val out = mutableListOf("domain=${encode(domain)}")
        var handledAppName = false
        var handledThread = false
        if (second != null && third != null && second.all(Char::isDigit) && third.all(Char::isDigit)) {
            out.add("thread=${encode(second)}")
            out.add("post=${encode(third)}")
            handledThread = true
        } else if (second != null && second.all(Char::isDigit)) {
            out.add("post=${encode(second)}")
        } else if (second != null && second.isNotBlank() && firstLower != "s" && !queryParams.containsKey("appname")) {
            // Named Telegram Mini App: t.me/botname/appname?startapp=...
            out.add("appname=${encode(second)}")
            handledAppName = true
        }

        for (key in RESOLVE_VALUE_PARAMS) {
            if (key == "appname" && handledAppName) continue
            if (key == "thread" && handledThread) continue
            if (key in RESOLVE_FLAG_PARAMS) continue
            appendIfPresent(out, queryParams, key)
        }
        for (key in RESOLVE_FLAG_PARAMS) {
            val value = queryParams[key] ?: continue
            if (value.isEmpty()) out.add(key) else out.add("$key=${encode(value)}")
        }
        return "tg://resolve?${out.joinToString("&")}"
    }

    private fun parseUriLenient(raw: String): URI? = try {
        URI(raw)
    } catch (_: Exception) {
        try {
            URI(raw.replace(" ", "%20"))
        } catch (_: Exception) {
            null
        }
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

package com.tgwsproxy.android

import com.tgwsproxy.android.links.TelegramLinkConverter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TelegramLinkConverterTest {
    @Test
    fun convertsCommonTelegramLinks() {
        assertEquals("tg://resolve?domain=durov", TelegramLinkConverter.toTgUri("https://t.me/durov"))
        assertEquals("tg://resolve?domain=durov", TelegramLinkConverter.toTgUri("https://T.ME./durov"))
        assertEquals("tg://resolve?domain=durov&post=42", TelegramLinkConverter.toTgUri("https://t.me/durov/42"))
        assertEquals("tg://resolve?domain=durov&post=42", TelegramLinkConverter.toTgUri("https://t.me/s/durov/42"))
        assertEquals("tg://join?invite=AbCdEf123", TelegramLinkConverter.toTgUri("https://t.me/+AbCdEf123"))
        assertEquals("tg://resolve?phone=79991234567", TelegramLinkConverter.toTgUri("https://t.me/+79991234567"))
        assertEquals("tg://join?invite=OldHash", TelegramLinkConverter.toTgUri("https://telegram.me/joinchat/OldHash"))
        assertEquals("tg://privatepost?channel=123456&post=789", TelegramLinkConverter.toTgUri("https://t.me/c/123456/789"))
        assertEquals(
            "tg://privatepost?channel=123456&thread=10&post=20",
            TelegramLinkConverter.toTgUri("https://t.me/c/123456/10/20"),
        )
        assertEquals(
            "tg://resolve?domain=mygroup&thread=10&post=20",
            TelegramLinkConverter.toTgUri("https://t.me/mygroup/10/20"),
        )
        assertEquals("tg://addstickers?set=Animals", TelegramLinkConverter.toTgUri("https://t.me/addstickers/Animals"))
        assertEquals("tg://addemoji?set=MyEmoji", TelegramLinkConverter.toTgUri("https://t.me/addemoji/MyEmoji"))
        assertEquals("tg://addlist?slug=myfolder", TelegramLinkConverter.toTgUri("https://t.me/addlist/myfolder"))
        assertEquals("tg://addtheme?slug=night", TelegramLinkConverter.toTgUri("https://t.me/addtheme/night"))
        assertEquals("tg://bg?slug=blue", TelegramLinkConverter.toTgUri("https://t.me/bg/blue"))
        assertEquals("tg://setlanguage?lang=ru", TelegramLinkConverter.toTgUri("https://t.me/setlanguage/ru"))
        assertEquals("tg://giftcode?slug=abc123", TelegramLinkConverter.toTgUri("https://t.me/giftcode/abc123"))
        assertEquals("tg://invoice?slug=inv9", TelegramLinkConverter.toTgUri("https://t.me/invoice/inv9"))
        assertEquals("tg://proxy?server=127.0.0.1&port=1443&secret=ddaa", TelegramLinkConverter.toTgUri("https://t.me/proxy?server=127.0.0.1&port=1443&secret=ddaa"))
        assertEquals("tg://resolve?domain=mybot&start=ref123", TelegramLinkConverter.toTgUri("https://t.me/mybot?start=ref123"))
        assertEquals(
            "tg://resolve?domain=mybot&appname=myapp&startapp=ref",
            TelegramLinkConverter.toTgUri("https://t.me/mybot/myapp?startapp=ref"),
        )
        assertEquals(
            "tg://resolve?domain=mybot&startgroup=true",
            TelegramLinkConverter.toTgUri("https://t.me/mybot?startgroup=true"),
        )
        assertEquals("tg://msg_url?url=https%3A%2F%2Fexample.com&text=hi", TelegramLinkConverter.toTgUri("https://t.me/share/url?url=https://example.com&text=hi"))
        assertEquals("tg://resolve?domain=channel&boost", TelegramLinkConverter.toTgUri("https://t.me/boost/channel"))
        assertEquals("tg://resolve?domain=channel&livestream", TelegramLinkConverter.toTgUri("https://t.me/channel?livestream"))
        assertEquals("tg://nft?slug=item-1", TelegramLinkConverter.toTgUri("https://t.me/nft/item-1"))
    }

    @Test
    fun ignoresNonTelegramUrls() {
        assertNull(TelegramLinkConverter.toTgUri("https://example.com/durov"))
        assertNull(TelegramLinkConverter.toTgUri("https://t.me/"))
        assertNull(TelegramLinkConverter.toTgUri("ftp://t.me/durov"))
    }
}

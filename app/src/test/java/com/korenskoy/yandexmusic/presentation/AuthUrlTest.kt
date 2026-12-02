package com.korenskoy.yandexmusic.presentation

import com.korenskoy.yandexmusic.presentation.auth.buildAuthUrl
import com.korenskoy.yandexmusic.presentation.auth.extractTokenFromUrl
import com.korenskoy.yandexmusic.presentation.auth.isTrustedYandexUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.net.URLDecoder

class AuthUrlTest {

    @Test
    fun acceptsOnlyHttpsYandexHosts() {
        assertTrue(isTrustedYandexUrl("https://music.yandex.ru/#access_token=abc"))
        assertTrue(isTrustedYandexUrl("https://oauth.yandex.com/verification_code#access_token=abc"))
        assertTrue(isTrustedYandexUrl("https://yandex.ru/"))
        assertFalse(isTrustedYandexUrl("http://music.yandex.ru/#access_token=abc"))
        assertFalse(isTrustedYandexUrl("https://evil.com/#access_token=abc"))
        assertFalse(isTrustedYandexUrl("https://yandex.ru.evil.com/#access_token=abc"))
        assertFalse(isTrustedYandexUrl("https://notyandex.ru/#access_token=abc"))
        assertFalse(isTrustedYandexUrl("intent://yandex.ru#Intent;end"))
    }

    @Test
    fun extractsTokenFromFragment() {
        assertEquals("y0_abc", extractTokenFromUrl("https://music.yandex.ru/#access_token=y0_abc&token_type=bearer&expires_in=31536000"))
        assertNull(extractTokenFromUrl("https://music.yandex.ru/?access_token=y0_abc"))
        assertNull(extractTokenFromUrl("https://music.yandex.ru/"))
    }

    @Test
    fun authUrlRequestsMinimalMusicAndAvatarScopesOnly() {
        val url = buildAuthUrl()
        assertTrue(isTrustedYandexUrl(url))
        val query = URI(url).rawQuery
        val params = query.split("&").associate { pair ->
            val parts = pair.split("=", limit = 2)
            parts[0] to URLDecoder.decode(parts.getOrElse(1) { "" }, "UTF-8")
        }
        assertEquals("token", params["response_type"])
        assertEquals("23cabbbdc6cd418abb4b39c32c41195d", params["client_id"])
        val scopes = params["scope"].orEmpty().split(" ").toSet()
        assertEquals(setOf("music:content", "music:read", "music:write", "login:avatar"), scopes)
        assertFalse(url.contains("login:info"))
        assertFalse(url.contains("login:email"))
        assertFalse(url.contains("login:birthday"))
        assertFalse(url.contains("cloud_api"))
    }
}

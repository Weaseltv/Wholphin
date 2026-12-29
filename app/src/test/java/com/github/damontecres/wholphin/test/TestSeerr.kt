package com.github.damontecres.wholphin.test

import com.github.damontecres.wholphin.ui.setup.seerr.createSeerrApiUrl
import com.github.damontecres.wholphin.ui.setup.seerr.createUrls
import com.github.damontecres.wholphin.ui.setup.seerr.migrateSeerrUrl
import org.junit.Assert.assertEquals
import org.junit.Test

class TestSeerr {
    @Test
    fun `candidate URLs preserve explicit schemes, ports and paths in fallback order`() {
        fun candidates(
            input: String,
            vararg expected: String,
        ) = assertEquals(input, expected.toList(), createUrls(input).map { it.toString() })

        candidates(
            "jellyseerr.com",
            "http://jellyseerr.com/",
            "https://jellyseerr.com/",
            "http://jellyseerr.com:5055/",
            "https://jellyseerr.com:5055/",
        )
        candidates("https://jellyseerr.com", "https://jellyseerr.com/", "https://jellyseerr.com:5055/")
        candidates("http://jellyseerr.com", "http://jellyseerr.com/", "http://jellyseerr.com:5055/")
        candidates("jellyseerr.com:5055", "http://jellyseerr.com:5055/", "https://jellyseerr.com:5055/")
        candidates("10.0.0.2:443", "http://10.0.0.2:443/", "https://10.0.0.2/")
        candidates("10.0.0.2:8080", "http://10.0.0.2:8080/", "https://10.0.0.2:8080/")
        candidates("http://10.0.0.2:80", "http://10.0.0.2/", "http://10.0.0.2:5055/")
        candidates("https://10.0.0.2:443", "https://10.0.0.2/", "https://10.0.0.2:5055/")
        candidates("https://jellyseerr.com/seerr/", "https://jellyseerr.com/seerr/", "https://jellyseerr.com:5055/seerr/")
    }

    @Test
    fun `Test build api url`() {
        var url = "https://jellyseerr.com/"
        assertEquals("https://jellyseerr.com/api/v1", createSeerrApiUrl(url))

        url = "https://jellyseerr.com/path"
        assertEquals("https://jellyseerr.com/path/api/v1", createSeerrApiUrl(url))

        url = "http://jellyseerr.com:5055/"
        assertEquals("http://jellyseerr.com:5055/api/v1", createSeerrApiUrl(url))

        url = "http://jellyseerr.com:7878/path/"
        assertEquals("http://jellyseerr.com:7878/path/api/v1", createSeerrApiUrl(url))

        url = "http://jellyseerr.com/api/v1"
        assertEquals("http://jellyseerr.com/api/v1", createSeerrApiUrl(url))

        url = "http://jellyseerr.com/api/v1/"
        assertEquals("http://jellyseerr.com/api/v1/", createSeerrApiUrl(url))

        url = "http://jellyseerr.com/path/api/v1"
        assertEquals("http://jellyseerr.com/path/api/v1", createSeerrApiUrl(url))
    }

    @Test
    fun `Test migration`() {
        assertEquals("http://10.0.0.2/", migrateSeerrUrl("http://10.0.0.2/api/v1"))
        assertEquals("https://10.0.0.2/", migrateSeerrUrl("https://10.0.0.2/api/v1"))
        assertEquals("http://10.0.0.2:5055/", migrateSeerrUrl("http://10.0.0.2:5055/api/v1"))
        assertEquals("http://10.0.0.2/", migrateSeerrUrl("http://10.0.0.2/api/v1/"))
        assertEquals("http://10.0.0.2/path/", migrateSeerrUrl("http://10.0.0.2/path/api/v1"))
        assertEquals("http://10.0.0.2/api/v1/", migrateSeerrUrl("http://10.0.0.2/api/v1/api/v1"))
        assertEquals("http://10.0.0.2/", migrateSeerrUrl("http://10.0.0.2/"))
        assertEquals("http://10.0.0.2/", migrateSeerrUrl("http://10.0.0.2"))
    }
}

package com.github.damontecres.wholphin.test

import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.services.UpdateChecker
import com.github.damontecres.wholphin.services.fallbackAssetName
import com.github.damontecres.wholphin.services.getDownloadUrl
import com.github.damontecres.wholphin.services.parseLatestTag
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert
import org.junit.Test

class TestUpdateChecker {
    @Test
    fun `download prefers the first device ABI for the build type and falls back to universal`() {
        val assets =
            buildJsonArray {
                for (name in listOf("debug", "release", "release-armeabi-v7a", "debug-arm64-v8a", "release-arm64-v8a")) {
                    add(
                        buildJsonObject {
                            put("name", "${BuildConfig.UPDATE_ASSET_NAME}-$name.apk")
                            put("browser_download_url", "https://example.org/$name.apk")
                        },
                    )
                }
            }

        val abis = listOf("arm64-v8a", "armeabi-v7a")
        Assert.assertEquals("https://example.org/release-arm64-v8a.apk", getDownloadUrl(assets, false, abis))
        Assert.assertEquals("https://example.org/debug-arm64-v8a.apk", getDownloadUrl(assets, true, abis))
        Assert.assertEquals("https://example.org/release.apk", getDownloadUrl(assets, false, listOf("unknown")))
        Assert.assertEquals("https://example.org/release.apk", getDownloadUrl(assets, false, emptyList()))
        Assert.assertEquals("https://example.org/debug.apk", getDownloadUrl(assets, true, emptyList()))
    }

    @Test
    fun `Latest tag is parsed from the release page redirect`() {
        Assert.assertEquals(
            "v1.2.11",
            parseLatestTag("https://github.com/Weaseltv/Wholphin/releases/tag/v1.2.11"),
        )
        Assert.assertEquals("v1.2.11", parseLatestTag("/Weaseltv/Wholphin/releases/tag/v1.2.11?x=1"))
        Assert.assertNull(parseLatestTag("https://github.com/Weaseltv/Wholphin/releases"))
        Assert.assertNull(parseLatestTag(null))
    }

    @Test
    fun `Fallback asset is the ABI split when published, else universal`() {
        Assert.assertEquals(
            "${UpdateChecker.ASSET_NAME}-release-arm64-v8a.apk",
            fallbackAssetName(listOf("arm64-v8a", "armeabi-v7a")),
        )
        Assert.assertEquals("${UpdateChecker.ASSET_NAME}-release.apk", fallbackAssetName(listOf("x86")))
        Assert.assertEquals("${UpdateChecker.ASSET_NAME}-release.apk", fallbackAssetName(emptyList()))
    }
}

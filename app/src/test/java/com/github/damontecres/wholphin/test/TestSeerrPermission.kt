package com.github.damontecres.wholphin.test

import com.github.damontecres.wholphin.data.model.SeerrPermission
import com.github.damontecres.wholphin.data.model.hasPermission
import com.github.damontecres.wholphin.services.SeerrUserConfig
import org.junit.Assert
import org.junit.Test

class TestSeerrPermission {
    @Test
    fun `admin and combined 4K permissions grant the right individual requests`() {
        val admin = SeerrPermission.ADMIN
        val all = SeerrPermission.REQUEST_4K
        val movie = SeerrPermission.REQUEST_4K_MOVIE
        val tv = SeerrPermission.REQUEST_4K_TV
        val permissions = setOf(admin, all, movie, tv)

        fun granted(
            mask: Int,
            vararg expected: SeerrPermission,
        ) {
            val user = SeerrUserConfig(id = 0, permissions = mask)
            Assert.assertEquals("mask $mask", expected.toSet(), permissions.filter { user.hasPermission(it) }.toSet())
        }

        granted(0)
        granted(2, admin, all, movie, tv)
        granted(1024, all, movie, tv)
        granted(2048, movie)
        granted(4096, tv)
        granted(6144, movie, tv)
        granted(7168, all, movie, tv)
    }
}

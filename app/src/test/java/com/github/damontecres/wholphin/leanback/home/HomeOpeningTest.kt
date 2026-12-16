package com.github.damontecres.wholphin.leanback.home

import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.ui.util.StringStringProvider
import com.github.damontecres.wholphin.util.HomeRowLoadingState
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.UUID

class HomeOpeningTest {
    private val title = StringStringProvider("Row")
    private val empty = HomeRowLoadingState.Success(title, emptyList())
    private val pending = HomeRowLoadingState.Pending(title)
    private val populated =
        HomeRowLoadingState.Success(
            title,
            listOf(BaseItem(BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.MOVIE))),
        )

    @Test
    fun `Opening skips empty Continue Watching without shifting card positions`() {
        assertEquals(2, openingRowCount(listOf(empty, populated, populated)))
        assertEquals(1, openingRowCount(listOf(populated, populated)))
        assertEquals(2, openingRowCount(listOf(pending, populated, pending)))
        assertEquals(0, openingRowCount(emptyList()))
    }

    @Test
    fun `Focus follows a disappearing row to real content and waits when none remains`() {
        assertEquals(2, replacementRow(listOf(populated, empty, populated), 1))
        assertEquals(0, replacementRow(listOf(populated, empty, pending), 1))
        assertEquals(0, replacementRow(listOf(populated), 2))
        assertNull(replacementRow(listOf(pending, empty), 1))
    }
}

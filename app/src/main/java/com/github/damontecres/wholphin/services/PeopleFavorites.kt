package com.github.damontecres.wholphin.services

import android.content.Context
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.Person
import com.github.damontecres.wholphin.data.model.mergeRepeated
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Gets people in media, specifically to check if they are favorited or not
 */
@Singleton
class PeopleFavorites
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val api: ApiClient,
    ) {
        suspend fun getPeopleFor(item: BaseItem): List<Person> {
            val dtoPeople = item.data.people
            if (dtoPeople.isNullOrEmpty()) return emptyList()
            val chunks = dtoPeople.map { it.id }.distinct().chunked(50)
            val favorites =
                coroutineScope {
                    chunks
                        .map { chunk ->
                            async {
                                api.itemsApi
                                    .getItems(
                                        GetItemsRequest(
                                            ids = chunk,
                                            fields = emptyList(),
                                            enableImages = false,
                                            enableUserData = true,
                                            enableTotalRecordCount = false,
                                        ),
                                    ).content.items
                            }
                        }.awaitAll()
                        .flatten()
                        .associateBy({ it.id }, { it.userData?.isFavorite ?: false })
                }
            return dtoPeople
                .map {
                    Person.fromDto(
                        context,
                        it,
                        favorites[it.id] ?: false,
                        api,
                    )
                }.mergeRepeated()
        }
    }

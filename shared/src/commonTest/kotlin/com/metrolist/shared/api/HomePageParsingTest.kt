package com.metrolist.shared.api

import com.metrolist.innertubex.InnerTube
import com.metrolist.shared.auth.YouTubeSyncState
import com.metrolist.shared.model.AlbumItem
import com.metrolist.shared.model.ArtistItem
import com.metrolist.shared.model.BrowseItem
import com.metrolist.shared.model.HomeSection
import com.metrolist.shared.model.PlaylistItem
import com.metrolist.shared.model.PodcastItem
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.model.heardInShortsItemIds
import com.metrolist.shared.model.isDesktopHomeDiscoverySection
import com.metrolist.shared.model.isHeardInShortsSection
import com.metrolist.shared.model.isQuickPicksSection
import com.metrolist.shared.model.mergeAndDeduplicateHomeSections
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.viewmodels.HomeViewModel.HomeUiState
import com.metrolist.shared.viewmodels.uncategorizedHomeSections
import com.metrolist.shared.viewmodels.withoutBlockedContent
import com.russhwolf.settings.MapSettings
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HomePageParsingTest {
    @Test
    fun repeatedUploadContinuationFailsWithoutLoopingOrReturningPartialSuccess() =
        runBlocking {
            var calls = 0
            val client =
                HttpClient(
                    MockEngine {
                        calls++
                        val shelf = """{"contents":[],"continuations":[{"nextContinuationData":{"continuation":"repeat"}}]}"""
                        val body =
                            if (calls == 1) {
                                """{"contents":{"sectionListRenderer":{"contents":[{"musicShelfRenderer":$shelf}]}}}"""
                            } else {
                                """{"continuationContents":{"musicShelfContinuation":$shelf}}"""
                            }
                        respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
                    },
                ) { install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) } }
            try {
                val repository = YouTubeRepository(InnerTube(client, retryDelay = {}).apply { cookie = "SAPISID=session" })
                assertTrue(repository.getLibraryUploadSongsResult(limit = null).isFailure)
                assertEquals(2, calls)
            } finally {
                client.close()
            }
        }

    @BeforeTest
    fun setUp() {
        Settings.replaceSharedForTest(Settings(MapSettings()))
    }

    @AfterTest
    fun tearDown() {
        Settings.replaceSharedForTest(null)
        YouTubeSyncState.clear()
    }

    @Test
    fun directUploadShelfContinuationKeepsPaging() =
        runBlocking {
            var calls = 0
            val client =
                HttpClient(
                    MockEngine {
                        calls++
                        val shelf =
                            if (calls <
                                3
                            ) {
                                """{"contents":[],"continuations":[{"nextContinuationData":{"continuation":"page-$calls"}}]}"""
                            } else {
                                """{"contents":[]}"""
                            }
                        val body =
                            if (calls == 1) {
                                """{"contents":{"sectionListRenderer":{"contents":[{"musicShelfRenderer":$shelf}]}}}"""
                            } else {
                                """{"continuationContents":{"musicShelfContinuation":$shelf}}"""
                            }
                        respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
                    },
                ) { install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) } }
            try {
                val repository = YouTubeRepository(InnerTube(client, retryDelay = {}).apply { cookie = "SAPISID=session" })
                repository.getLibraryUploadSongs(limit = null)
                assertEquals(3, calls)
            } finally {
                client.close()
            }
        }

    private fun repository(
        response: String,
        status: HttpStatusCode = HttpStatusCode.OK,
        authenticated: Boolean = false,
    ): YouTubeRepository {
        val client =
            HttpClient(
                MockEngine {
                    respond(
                        content = response,
                        status = status,
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                },
            ) {
                install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
            }
        val innerTube = InnerTube(client, retryDelay = {})
        if (authenticated) innerTube.cookie = "SAPISID=test"
        return YouTubeRepository(innerTube)
    }

    private companion object {
        const val SIGNED_OUT_HOME_RESPONSE =
            """{"responseContext":{"serviceTrackingParams":[
              {"service":"GFEEDBACK","params":[{"key":"logged_in","value":"0"}]},
              {"service":"CSI","params":[{"key":"yt_li","value":"0"}]}
            ]}}"""

        fun libraryAlbumShelves(endpointInTitle: Boolean): String {
            val endpoint = """{"browseEndpoint":{"browseId":"FEmusic_library_landing","params":"library-params"}}"""
            val titleEndpoint = if (endpointInTitle) """, "navigationEndpoint":$endpoint""" else ""
            val moreButton = if (endpointInTitle) "" else """, "moreContentButton":{"buttonRenderer":{"navigationEndpoint":$endpoint}}"""
            return """
                {"musicCarouselShelfRenderer":{
                  "header":{"musicCarouselShelfBasicHeaderRenderer":{
                    "title":{"runs":[{"text":"De tu biblioteca"$titleEndpoint}]}$moreButton,
                    "strapline":{"simpleText":"Saved releases"}
                  }},
                  "contents":[$LIBRARY_MIXED_ITEMS, {"continuationItemRenderer":{
                    "continuationEndpoint":{"continuationCommand":{"token":"library-next"}}
                  }}]
                }},
                {"musicCarouselShelfRenderer":{
                  "header":{"musicCarouselShelfBasicHeaderRenderer":{
                    "title":{"runs":[{"text":"Empty library shelf","navigationEndpoint":{
                      "browseEndpoint":{"browseId":"FEmusic_library"}
                    }}]}
                  }},
                  "contents":[{"musicResponsiveListItemRenderer":{
                    "flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Saved song"}]}}}],
                    "playlistItemData":{"videoId":"saved-song"}
                  }}]
                }},
                {"musicCarouselShelfRenderer":{
                  "header":{"musicCarouselShelfBasicHeaderRenderer":{
                    "title":{"runs":[{"text":"From your library","navigationEndpoint":{
                      "browseEndpoint":{"browseId":"FEmusic_recommendations","params":"recommendation-params"}
                    }}]}
                  }},
                  "contents":[$LIBRARY_MIXED_ITEMS]
                }}
                """
        }

        const val LIBRARY_MIXED_ITEMS =
            """
            {"musicResponsiveListItemRenderer":{
              "flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Saved song"}]}}}],
              "playlistItemData":{"videoId":"saved-song"}
            }},
            {"musicTwoRowItemRenderer":{
              "title":{"runs":[{"text":"Saved album"}]},
              "navigationEndpoint":{"browseEndpoint":{"browseId":"MPREb_album"}}
            }},
            {"musicTwoRowItemRenderer":{
              "title":{"runs":[{"text":"Saved playlist"}]},
              "navigationEndpoint":{"browseEndpoint":{"browseId":"VLPL_saved"}}
            }},
            {"musicTwoRowItemRenderer":{
              "title":{"runs":[{"text":"Saved EP"}]},
              "subtitle":{"runs":[{"text":"EP"}]},
              "navigationEndpoint":{"browseEndpoint":{"browseId":"MPREb_ep"}}
            }},
            {"musicTwoRowItemRenderer":{
              "title":{"runs":[{"text":"Saved artist"}]},
              "navigationEndpoint":{"browseEndpoint":{"browseId":"UC_saved"}}
            }},
            {"musicTwoRowItemRenderer":{
              "title":{"runs":[{"text":"Saved single"}]},
              "subtitle":{"runs":[{"text":"Single"}]},
              "navigationEndpoint":{"browseEndpoint":{"browseId":"MPREb_single"}}
            }}
            """

        const val EXPLORE_RESPONSE =
            """
            {
              "contents": {"singleColumnBrowseResultsRenderer": {"tabs": [{"tabRenderer": {"content": {
                "sectionListRenderer": {"contents": [
                  {"musicCategoryListRenderer": {"items": [
                    {"musicCategoryListItemRenderer": {
                      "title": {"runs": [{"text": "New releases"}]},
                      "navigationEndpoint": {"browseEndpoint": {"browseId": "FEmusic_new_releases"}}
                    }}
                  ]}},
                  {"musicCarouselShelfRenderer": {
                    "header": {"musicCarouselShelfBasicHeaderRenderer": {
                      "title": {"runs": [{
                        "text": "Moods and genres",
                        "navigationEndpoint": {"browseEndpoint": {"browseId": "FEmusic_moods_and_genres"}}
                      }]}
                    }},
                    "contents": [
                      {"musicNavigationButtonRenderer": {
                        "buttonText": {"runs": [{"text": "Chill"}]},
                        "clickCommand": {"browseEndpoint": {"browseId": "FEmusic_moods_and_genres_category", "params": "chill"}}
                      }},
                      {"musicNavigationButtonRenderer": {
                        "buttonText": {"runs": [{"text": "Energise"}]},
                        "clickCommand": {"browseEndpoint": {"browseId": "FEmusic_moods_and_genres_category", "params": "energy"}}
                      }}
                    ]
                  }}
                ]}
              }}}]}}
            }
            """

        const val SELECTED_TAB_RESPONSE =
            """
            {
              "contents": {"singleColumnBrowseResultsRenderer": {"tabs": [
                {"tabRenderer": {"content": {"sectionListRenderer": {"contents": []}}}},
                {"tabRenderer": {"selected": true, "content": {
                  "sectionListRenderer": {"contents": [{"musicCarouselShelfRenderer": {
                    "header": {"musicCarouselShelfBasicHeaderRenderer": {"title": {"runs": [{"text": "Quick picks"}]}}},
                    "contents": [{"musicResponsiveListItemRenderer": {
                      "flexColumns": [{"musicResponsiveListItemFlexColumnRenderer": {
                        "text": {"runs": [{"text": "Selected song"}]}
                      }}],
                      "playlistItemData": {"videoId": "selected-song"}
                    }}]
                  }}]}
                }}}
              ]}}
            }
            """

        const val CONTINUATION_RESPONSE =
            """
            {
              "continuationContents": {"sectionListContinuation": {
                "contents": [{"musicCarouselShelfRenderer": {
                  "header": {"musicCarouselShelfBasicHeaderRenderer": {"title": {"runs": [
                    {"text": "Quick "}, {"text": "picks"}
                  ]}}},
                  "numItemsPerColumn": "4",
                  "contents": [{"musicResponsiveListItemRenderer": {
                    "flexColumns": [{"musicResponsiveListItemFlexColumnRenderer": {
                      "text": {"runs": [{"text": "Song one"}]}
                    }}],
                    "playlistItemData": {"videoId": "song-1"}
                  }}]
                }}, {"musicCarouselShelfRenderer": {
                  "header": {"musicCarouselShelfBasicHeaderRenderer": {"title": {"runs": [
                    {"text": "One row"}
                  ]}}},
                  "numItemsPerColumn": "1",
                  "contents": [{"musicResponsiveListItemRenderer": {
                    "flexColumns": [{"musicResponsiveListItemFlexColumnRenderer": {
                      "text": {"runs": [{"text": "Song two"}]}
                    }}],
                    "playlistItemData": {"videoId": "song-2"}
                  }}]
                }}],
                "continuations": [{"nextContinuationData": {"continuation": "page-2"}}]
              }}
            }
            """

        const val PLAYLIST_LIBRARY_RESPONSE =
            """
            {
              "header": {"musicEditablePlaylistDetailHeaderRenderer": {}},
              "contents": {"singleColumnBrowseResultsRenderer": {"tabs": [{"tabRenderer": {"content": {
                "sectionListRenderer": {"contents": [{"gridRenderer": {"items": [
                  {"musicTwoRowItemRenderer": {
                    "title": {"runs": [{"text": "Liked Music"}]},
                    "navigationEndpoint": {"browseEndpoint": {"browseId": "VLLM"}}
                  }},
                  {"musicTwoRowItemRenderer": {
                    "title": {"runs": [{"text": "New Episodes"}]},
                    "navigationEndpoint": {"browseEndpoint": {"browseId": "VLRDPN"}}
                  }},
                  {"musicTwoRowItemRenderer": {
                    "title": {"runs": [{"text": "My playlist"}]},
                    "navigationEndpoint": {"browseEndpoint": {"browseId": "VLPL_user"}}
                  }},
                  {"musicTwoRowItemRenderer": {
                    "title": {"runs": [{"text": "Episodes for Later"}]},
                    "navigationEndpoint": {"browseEndpoint": {"browseId": "VLSE"}}
                  }}
                ]}}]}
              }}}]}}
            }
            """

        const val LIST_CONTINUATION_RESPONSE =
            """
            {
              "continuationContents": {"sectionListContinuation": {
                "contents": [{"musicShelfRenderer": {
                  "title": {"runs": [{"text": "Discovery list"}]},
                  "contents": [{"musicResponsiveListItemRenderer": {
                    "flexColumns": [{"musicResponsiveListItemFlexColumnRenderer": {
                      "text": {"runs": [{"text": "Recommended song"}]}
                    }}],
                    "playlistItemData": {"videoId": "recommended-song"}
                  }}]
                }}]
              }}
            }
            """

        const val HOME_PLAYLIST_SHELF_RESPONSE =
            """
            {
              "contents": {"singleColumnBrowseResultsRenderer": {"tabs": [{"tabRenderer": {"content": {
                "sectionListRenderer": {"contents": [
                  {"musicPlaylistShelfRenderer": {
                    "title": {"runs": [{"text": "Titres"}]},
                    "contents": [{"musicResponsiveListItemRenderer": {
                      "flexColumns": [{"musicResponsiveListItemFlexColumnRenderer": {
                        "text": {"runs": [{"text": "Personal song"}]}
                      }}],
                      "playlistItemData": {"videoId": "personal-song"}
                    }}]
                  }},
                  {"musicShelfRenderer": {
                    "title": {"runs": [{"text": "Pistes"}]},
                    "contents": [{"musicResponsiveListItemRenderer": {
                      "flexColumns": [{"musicResponsiveListItemFlexColumnRenderer": {
                        "text": {"runs": [{"text": "Personal list song"}]}
                      }}],
                      "playlistItemData": {"videoId": "personal-list-song"}
                    }}]
                  }},
                  {"musicCarouselShelfRenderer": {
                    "header": {"musicCarouselShelfBasicHeaderRenderer": {
                      "title": {"runs": [{"text": "Selection editoriale"}]}
                    }},
                    "contents": [{"musicTwoRowItemRenderer": {
                      "title": {"runs": [{"text": "Editorial playlist"}]},
                      "navigationEndpoint": {"browseEndpoint": {"browseId": "VLPL_editorial"}}
                    }}]
                  }}
                ]}
              }}}]}}
            }
            """

        const val HEARD_IN_SHORTS_CONTINUATION_RESPONSE =
            """
            {
              "continuationContents": {"sectionListContinuation": {
                "contents": [
                  {"musicCarouselShelfRenderer": {
                    "header": {"musicCarouselShelfBasicHeaderRenderer": {
                      "title": {"runs": [{"text": "Quick picks"}]},
                      "moreContentButton": {"buttonRenderer": {
                        "navigationEndpoint": {"watchEndpoint": {"videoId": "pick-1"}}
                      }}
                    }},
                    "numItemsPerColumn": "4",
                    "contents": [
                      {"musicResponsiveListItemRenderer": {
                        "flexColumns": [{"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Pick one"}]}}}],
                        "playlistItemData": {"videoId": "pick-1"}
                      }},
                      {"musicResponsiveListItemRenderer": {
                        "flexColumns": [{"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Shared shorts song"}]}}}],
                        "playlistItemData": {"videoId": "shorts-shared"}
                      }}
                    ]
                  }},
                  {"musicCarouselShelfRenderer": {
                    "header": {"musicCarouselShelfBasicHeaderRenderer": {
                      "title": {"runs": [{"text": "Heard in Shorts"}]},
                      "moreContentButton": {"buttonRenderer": {
                        "navigationEndpoint": {"watchEndpoint": {"videoId": "shorts-shared"}}
                      }}
                    }},
                    "numItemsPerColumn": "4",
                    "contents": [
                      {"musicResponsiveListItemRenderer": {
                        "flexColumns": [{"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Shared shorts song"}]}}}],
                        "playlistItemData": {"videoId": "shorts-shared"}
                      }},
                      {"musicResponsiveListItemRenderer": {
                        "flexColumns": [{"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Shorts only"}]}}}],
                        "playlistItemData": {"videoId": "shorts-only"}
                      }}
                    ]
                  }},
                  {"musicCarouselShelfRenderer": {
                    "header": {"musicCarouselShelfBasicHeaderRenderer": {
                      "title": {"runs": [{"text": "Shorts에서 들은 음악"}]},
                      "moreContentButton": {"buttonRenderer": {
                        "navigationEndpoint": {"browseEndpoint": {"browseId": "FEmusic_quickpicks_shorts"}}
                      }}
                    }},
                    "numItemsPerColumn": "4",
                    "contents": [
                      {"musicResponsiveListItemRenderer": {
                        "flexColumns": [{"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Korean shorts song"}]}}}],
                        "playlistItemData": {"videoId": "shorts-ko"}
                      }}
                    ]
                  }},
                  {"musicCarouselShelfRenderer": {
                    "header": {"musicCarouselShelfBasicHeaderRenderer": {
                      "title": {"runs": [{
                        "text": "Similar to The Shorts",
                        "navigationEndpoint": {"browseEndpoint": {"browseId": "UC_the_shorts"}}
                      }]}
                    }},
                    "contents": [
                      {"musicResponsiveListItemRenderer": {
                        "flexColumns": [{"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Artist track"}]}}}],
                        "playlistItemData": {"videoId": "artist-track"}
                      }}
                    ]
                  }},
                  {"musicCarouselShelfRenderer": {
                    "header": {"musicCarouselShelfBasicHeaderRenderer": {
                      "title": {"runs": [{"text": "Short listens"}]}
                    }},
                    "contents": [
                      {"musicResponsiveListItemRenderer": {
                        "flexColumns": [{"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Short track"}]}}}],
                        "playlistItemData": {"videoId": "short-track"}
                      }}
                    ]
                  }}
                ]
              }}
            }
            """
    }
}

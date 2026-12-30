/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

@file:OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
)
@file:Suppress("FunctionName", "ktlint:standard:no-wildcard-imports")

package com.metrolist.shared.ui.settings

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import com.metrolist.shared.generated.resources.*
import com.metrolist.shared.settings.BlockedContent
import com.metrolist.shared.settings.OfflineMode
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.ui.icons.MetrolistIcons
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

@Composable
internal fun SettingsUiRegistryBuilder.registerContentSettings(host: SharedSettingsHost) {
    val settings = Settings.shared
    val soundProofDescription = stringResource(Res.string.skip_soundproof_artists_desc)
    val linkColor = MaterialTheme.colorScheme.primary
    page(
        id = SettingsPageId.CONTENT,
        title = stringResource(Res.string.settings_content_title),
        subtitle = stringResource(Res.string.settings_content_description),
        icon = MetrolistIcons.Outlined.Language,
        tone = SettingsTone.ROSE,
    ) {
        octoServerGroup()
        octoImportGroups()
        octoDownloadGroups()
        // Content language and country only steered YouTube Music results, which Octo does not use.
        val appLanguageChoices = host.hostChoices[SettingsHostChoice.APP_LANGUAGE].orEmpty()
        if (appLanguageChoices.isNotEmpty()) {
            group("localization", stringResource(Res.string.settings_localization)) {
                if (appLanguageChoices.isNotEmpty()) {
                    choice(
                        id = "appLanguage",
                        title = stringResource(Res.string.app_language),
                        valueLabel = appLanguageChoices.firstOrNull { it.id == settings.appLanguage }?.label ?: settings.appLanguage,
                        choices = appLanguageChoices,
                        selectedChoiceId = settings.appLanguage,
                    ) { host.onHostChoiceSelected(SettingsHostChoice.APP_LANGUAGE, it) }
                }
            }
        }
        group("network", stringResource(Res.string.settings_network)) {
            // Desktop networks are never reported as mobile data, so only blocking everything applies there.
            if (host.platform == SettingsPlatform.DESKTOP) {
                switch(
                    id = "offlineMode",
                    title = stringResource(Res.string.offline_mode),
                    description = stringResource(Res.string.offline_mode_no_internet_desc),
                    checked = settings.offlineMode == OfflineMode.NO_INTERNET,
                ) { settings.offlineMode = if (it) OfflineMode.NO_INTERNET else OfflineMode.OFF }
            } else {
                val offlineModeChoices =
                    listOf(
                        SettingsChoice(OfflineMode.OFF.name, stringResource(Res.string.offline_mode_off)),
                        SettingsChoice(OfflineMode.WIFI_ONLY.name, stringResource(Res.string.offline_mode_wifi_only)),
                        SettingsChoice(OfflineMode.NO_INTERNET.name, stringResource(Res.string.offline_mode_no_internet)),
                    )
                choice(
                    id = "offlineMode",
                    title = stringResource(Res.string.offline_mode),
                    description =
                        stringResource(
                            when (settings.offlineMode) {
                                OfflineMode.OFF -> Res.string.offline_mode_desc
                                OfflineMode.WIFI_ONLY -> Res.string.offline_mode_wifi_only_desc
                                OfflineMode.NO_INTERNET -> Res.string.offline_mode_no_internet_desc
                            },
                        ),
                    valueLabel = offlineModeChoices.first { it.id == settings.offlineMode.name }.label,
                    choices = offlineModeChoices,
                    selectedChoiceId = settings.offlineMode.name,
                ) { settings.offlineMode = OfflineMode.valueOf(it) }
            }
        }
        group("filtering", stringResource(Res.string.content_filters_filtering)) {
            switch(
                id = "hideExplicit",
                title = stringResource(Res.string.hide_explicit),
                description = stringResource(Res.string.hide_explicit_desc),
                checked = settings.hideExplicit,
                enabled = !settings.explicitOnly,
            ) {
                settings.hideExplicit = it
                if (it) settings.explicitOnly = false
                BlockedContent.contentFiltersChanged()
                host.onSettingChanged(SettingsChangeEffect.CONTENT, null)
            }
            switch(
                id = "explicitOnly",
                title = stringResource(Res.string.explicit_only),
                description = stringResource(Res.string.explicit_only_desc),
                checked = settings.explicitOnly,
                enabled = !settings.hideExplicit,
            ) {
                settings.explicitOnly = it
                if (it) settings.hideExplicit = false
                BlockedContent.contentFiltersChanged()
                host.onSettingChanged(SettingsChangeEffect.CONTENT, null)
            }
            if (host.platform == SettingsPlatform.ANDROID) {
                switch(
                    id = "skipSoundProofArtists",
                    title = stringResource(Res.string.skip_soundproof_artists),
                    description = soundProofDescription,
                    annotatedDescription =
                        sourceLink(
                            soundProofDescription,
                            "https://github.com/NuclearBlox/SoundProof-Dumps",
                            "SoundProof",
                            linkColor,
                        ),
                    checked = settings.skipSoundProofArtists,
                ) { settings.skipSoundProofArtists = it }
            }
            switch(
                id = "hideShortSongs",
                title = stringResource(Res.string.hide_short_songs),
                description = stringResource(Res.string.hide_short_songs_desc),
                checked = settings.hideShortSongs,
            ) {
                settings.hideShortSongs = it
                BlockedContent.contentFiltersChanged()
                host.onSettingChanged(SettingsChangeEffect.CONTENT, null)
            }
            slider(
                id = "minimumDuration",
                title = stringResource(Res.string.minimum_song_duration),
                description =
                    if (settings.hideShortSongs) {
                        stringResource(Res.string.minimum_song_duration_desc, settings.minimumSongDurationSeconds)
                    } else {
                        stringResource(Res.string.settings_requires_enabled, stringResource(Res.string.hide_short_songs))
                    },
                enabled = settings.hideShortSongs,
                valueLabel = stringResource(Res.string.settings_seconds_value, settings.minimumSongDurationSeconds),
                value = settings.minimumSongDurationSeconds.toFloat(),
                range = 15f..180f,
                steps = 10,
                valueFormatter = { stringResource(Res.string.settings_seconds_value, it.roundToInt()) },
            ) {
                settings.minimumSongDurationSeconds = it.roundToInt()
                BlockedContent.contentFiltersChanged()
                host.onSettingChanged(SettingsChangeEffect.CONTENT, null)
            }
        }
        val artistIconSourceChoices = host.hostChoices[SettingsHostChoice.ARTIST_ICON_SOURCE].orEmpty()
        val artistBannerSourceChoices = host.hostChoices[SettingsHostChoice.ARTIST_BANNER_SOURCE].orEmpty()
        if (artistIconSourceChoices.isNotEmpty() || artistBannerSourceChoices.isNotEmpty()) {
            group("artistSources", stringResource(Res.string.settings_artist_sources)) {
                if (artistIconSourceChoices.isNotEmpty()) {
                    choice(
                        id = "artistIconSource",
                        title = stringResource(Res.string.settings_artist_icon_source),
                        valueLabel = artistIconSourceChoices.firstOrNull { it.id == settings.artistIconSource }?.label,
                        choices = artistIconSourceChoices,
                        selectedChoiceId = settings.artistIconSource,
                        description = stringResource(Res.string.settings_artist_icon_summary),
                    ) { host.onHostChoiceSelected(SettingsHostChoice.ARTIST_ICON_SOURCE, it) }
                }
                if (artistBannerSourceChoices.isNotEmpty()) {
                    choice(
                        id = "artistBannerSource",
                        title = stringResource(Res.string.settings_artist_banner_source),
                        valueLabel = artistBannerSourceChoices.firstOrNull { it.id == settings.artistBannerSource }?.label,
                        choices = artistBannerSourceChoices,
                        selectedChoiceId = settings.artistBannerSource,
                        description = stringResource(Res.string.settings_artist_banner_summary),
                    ) { host.onHostChoiceSelected(SettingsHostChoice.ARTIST_BANNER_SOURCE, it) }
                }
            }
        }
        group(
            "autoPlaylists",
            stringResource(Res.string.appearance_auto_playlists),
            description = stringResource(Res.string.settings_auto_playlist_summary),
        ) {
            switch(
                "showLiked",
                stringResource(Res.string.appearance_show_liked_playlist),
                checked = settings.showLikedPlaylist,
            ) {
                settings.showLikedPlaylist = it
            }
            switch(
                "showDownloaded",
                stringResource(Res.string.appearance_show_downloaded_playlist),
                checked = settings.showDownloadedPlaylist,
            ) {
                settings.showDownloadedPlaylist = it
            }
            switch(
                "showTop",
                stringResource(Res.string.appearance_show_top_playlist),
                checked = settings.showTopPlaylist,
            ) {
                settings.showTopPlaylist = it
            }
            switch(
                "showCached",
                stringResource(Res.string.appearance_show_cached_playlist),
                checked = settings.showCachedPlaylist,
            ) {
                settings.showCachedPlaylist = it
            }
        }
        group(
            id = "homeSections",
            title = stringResource(Res.string.settings_home_sections),
            description = stringResource(Res.string.settings_home_sections_description),
        ) {
            switch(
                id = "showOnlySelectedHomeSections",
                title = stringResource(Res.string.settings_home_sections_selected_only),
                description = stringResource(Res.string.settings_home_sections_selected_only_description),
                checked = settings.showOnlySelectedHomeSections,
            ) { settings.showOnlySelectedHomeSections = it }
            host.homeSections.forEach { section ->
                switch(
                    id = "homeSection:${section.id}",
                    title = section.title,
                    description = section.description,
                    checked = section.visible,
                ) { visible -> host.onHomeSectionVisibilityChanged(section.preferenceKey, visible) }
            }
        }
    }
}

private fun sourceLink(
    description: String,
    url: String,
    sourceName: String,
    linkColor: Color,
) = buildAnnotatedString {
    append(description)
    val sourceIndex = description.indexOf(sourceName)
    val start = if (sourceIndex >= 0) sourceIndex else length.also { append(" ") } + 1
    if (sourceIndex < 0) append(url)
    addLink(
        LinkAnnotation.Url(
            url,
            TextLinkStyles(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)),
        ),
        start,
        if (sourceIndex >= 0) start + sourceName.length else length,
    )
}

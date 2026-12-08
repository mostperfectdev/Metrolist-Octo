package com.metrolist.shared.ui.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.metrolist.shared.ui.settings.SettingsConfirmationDialog
import com.metrolist.shared.ui.settings.SettingsControl
import com.metrolist.shared.ui.settings.SettingsItemGroup
import com.metrolist.shared.ui.settings.SettingsPageId
import com.metrolist.shared.ui.settings.SettingsTextDialog
import com.metrolist.shared.ui.settings.SharedSettingsHost
import com.metrolist.shared.ui.settings.rememberMetrolistSettingsRegistry

@Composable
fun OnboardingPreferences(
    page: OnboardingPage,
    host: SharedSettingsHost,
) {
    var settingsRevision by remember { mutableIntStateOf(0) }
    var dialogItemId by remember { mutableStateOf<String?>(null) }
    val registry = rememberMetrolistSettingsRegistry(host, settingsRevision)
    val entries =
        when (page) {
            OnboardingPage.OCTO_SERVER -> {
                mapOf(
                    SettingsPageId.CONTENT to setOf("octoServerAddress", "octoUsername", "octoPassword", "octoConnect", "octoSignOut"),
                )
            }

            OnboardingPage.LANGUAGE_LYRICS -> {
                mapOf(
                    SettingsPageId.CONTENT to setOf("appLanguage"),
                    SettingsPageId.LYRICS_AI_TRANSLATION to setOf("translationEnabled"),
                    SettingsPageId.LYRICS_ROMANIZATION to setOf("romanizationLargerText", "showSecondaryLyrics"),
                )
            }

            OnboardingPage.PLAYBACK -> {
                mapOf(SettingsPageId.PLAYER to setOf("castEnabled"))
            }

            else -> {
                emptyMap()
            }
        }
    Column(Modifier.fillMaxWidth().padding(top = 24.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
        entries.forEach { (pageId, itemIds) ->
            registry[pageId]?.groups?.forEach { group ->
                val items = group.items.filter { it.id in itemIds }
                if (items.isNotEmpty()) {
                    SettingsItemGroup(
                        group = group.copy(items = items),
                        highlightedItemId = null,
                        onSettingValueChanged = { settingsRevision++ },
                        onItemClick = { item ->
                            when {
                                item.control == SettingsControl.TEXT -> {
                                    dialogItemId = item.id
                                }

                                item.control == SettingsControl.ACTION && item.confirmationMessage != null -> {
                                    dialogItemId = item.id
                                }

                                item.control == SettingsControl.ACTION -> {
                                    item.onClick?.invoke()
                                    settingsRevision++
                                }
                            }
                        },
                        horizontalPadding = 0.dp,
                        showHeading = false,
                    )
                }
            }
        }
    }
    // Look the item up again so the dialog always edits the current value.
    val dialogItem =
        dialogItemId?.let { id ->
            entries.keys.firstNotNullOfOrNull { pageId ->
                registry[pageId]?.groups?.firstNotNullOfOrNull { group -> group.items.firstOrNull { it.id == id } }
            }
        }
    dialogItem?.let { item ->
        when (item.control) {
            SettingsControl.TEXT -> {
                SettingsTextDialog(item, onDismiss = { dialogItemId = null }, onSettingValueChanged = { settingsRevision++ })
            }

            SettingsControl.ACTION -> {
                SettingsConfirmationDialog(item, onDismiss = { dialogItemId = null }, onSettingValueChanged = { settingsRevision++ })
            }

            else -> {
            }
        }
    }
}

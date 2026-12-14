/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

@file:Suppress("FunctionName", "ktlint:standard:no-wildcard-imports")

package com.metrolist.shared.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.metrolist.shared.generated.resources.*
import com.metrolist.shared.octo.OctoFixIssue
import com.metrolist.shared.octo.OctoSongFix
import com.metrolist.shared.octo.OctoSongFixNotice
import com.metrolist.shared.octo.OctoSongFixPutBack
import com.metrolist.shared.octo.OctoSongFixSheet
import com.metrolist.shared.octo.OctoWrongVersion
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource

/** The Fix this song sheet wherever it is opened, and the notices of fixes that end, with Undo for a swap. */
@Composable
fun OctoSongFixHost(snackbarHostState: SnackbarHostState) {
    LaunchedEffect(snackbarHostState) {
        OctoSongFix.notices.collect { notice ->
            when (notice) {
                is OctoSongFixNotice.Replaced -> {
                    val result =
                        snackbarHostState.showSnackbar(
                            message = getString(Res.string.octo_fix_replaced, notice.song.title),
                            actionLabel = if (notice.canPutBack) getString(Res.string.undo) else null,
                            withDismissAction = notice.canPutBack,
                            duration = if (notice.canPutBack) SnackbarDuration.Long else SnackbarDuration.Short,
                        )
                    if (result == SnackbarResult.ActionPerformed) OctoSongFix.undo(notice.song)
                }

                is OctoSongFixNotice.PutBack -> {
                    snackbarHostState.showSnackbar(getString(Res.string.octo_fix_put_back_done, notice.song.title))
                }

                is OctoSongFixNotice.Failed -> {
                    snackbarHostState.showSnackbar(getString(Res.string.octo_fix_song_failed, notice.song.title))
                }
            }
        }
    }
    val sheet by OctoSongFix.sheet.collectAsState()
    sheet?.let { OctoSongFixDialog(it) }
}

@Composable
private fun OctoSongFixDialog(sheet: OctoSongFixSheet) {
    val song = sheet.song
    AlertDialog(
        onDismissRequest = OctoSongFix::close,
        title = {
            Column {
                Text(stringResource(Res.string.octo_fix_song))
                Text(
                    text = listOf(song.title, song.artists.joinToString(", ") { it.name }).filter(String::isNotBlank).joinToString(" · "),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when (sheet) {
                    is OctoSongFixSheet.Loading -> {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            CircularProgressIndicator()
                            Text(stringResource(Res.string.octo_fix_loading))
                        }
                    }

                    is OctoSongFixSheet.LoadFailed -> {
                        Text(sheet.message ?: stringResource(Res.string.octo_fix_load_failed))
                    }

                    is OctoSongFixSheet.Unavailable -> {
                        Text(stringResource(Res.string.octo_fix_unavailable))
                    }

                    is OctoSongFixSheet.Choosing -> {
                        ChoosingContent(sheet)
                    }

                    is OctoSongFixSheet.Working -> {
                        val status = sheet.status
                        val index = status.candidateIndex?.takeIf { it > 0 }
                        val total = status.candidateTotal?.takeIf { it > 0 }
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text(
                            status.stageText?.trim()?.takeIf(String::isNotEmpty)
                                ?: if (index != null && total != null) {
                                    stringResource(Res.string.octo_fix_checking_copy, index, total)
                                } else {
                                    stringResource(Res.string.octo_fix_working)
                                },
                        )
                        if (sheet.connectionLost) {
                            Text(
                                stringResource(Res.string.octo_fix_connection_lost),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        Text(
                            stringResource(Res.string.octo_fix_working_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    is OctoSongFixSheet.RequestSent -> {
                        Text(stringResource(Res.string.octo_fix_request_sent))
                    }

                    is OctoSongFixSheet.NotFound -> {
                        Text(stringResource(Res.string.octo_fix_not_found))
                    }

                    is OctoSongFixSheet.Failed -> {
                        Text(sheet.detail ?: stringResource(Res.string.octo_fix_failed))
                    }
                }
            }
        },
        confirmButton = {
            when (sheet) {
                is OctoSongFixSheet.LoadFailed -> {
                    TextButton(onClick = OctoSongFix::retry) { Text(stringResource(Res.string.try_again)) }
                }

                is OctoSongFixSheet.Choosing -> {
                    TextButton(onClick = OctoSongFix::submit, enabled = sheet.canSubmit) {
                        Text(stringResource(if (sheet.requestsFix) Res.string.octo_fix_request else Res.string.octo_fix_replace))
                    }
                }

                is OctoSongFixSheet.NotFound, is OctoSongFixSheet.Failed -> {
                    TextButton(onClick = OctoSongFix::back) { Text(stringResource(Res.string.back)) }
                }

                else -> {
                    TextButton(onClick = OctoSongFix::close) { Text(stringResource(Res.string.close)) }
                }
            }
        },
        dismissButton = {
            when (sheet) {
                is OctoSongFixSheet.LoadFailed, is OctoSongFixSheet.Choosing, is OctoSongFixSheet.NotFound, is OctoSongFixSheet.Failed -> {
                    TextButton(onClick = OctoSongFix::close) {
                        Text(stringResource(if (sheet is OctoSongFixSheet.Choosing) Res.string.cancel else Res.string.close))
                    }
                }

                else -> {}
            }
        },
    )
}

@Composable
private fun ChoosingContent(sheet: OctoSongFixSheet.Choosing) {
    sheet.putBack?.let { putBack ->
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(Res.string.octo_fix_put_back_title), style = MaterialTheme.typography.titleSmall)
            Text(
                putBackSummary(putBack),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(onClick = OctoSongFix::putBack, enabled = !sheet.submitting) {
                Text(stringResource(Res.string.octo_fix_put_back))
            }
        }
    }
    if (sheet.options.canReplace || sheet.options.canRequestFix) {
        Text(stringResource(Res.string.octo_fix_what_is_wrong), style = MaterialTheme.typography.titleSmall)
        OctoFixIssue.entries.forEach { issue ->
            val (title, detail) = issue.words()
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .selectable(
                            selected = sheet.issue == issue,
                            enabled = !sheet.submitting,
                            role = Role.RadioButton,
                            onClick = { OctoSongFix.selectIssue(issue) },
                        ).padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = sheet.issue == issue, onClick = null, enabled = !sheet.submitting)
                Column(modifier = Modifier.padding(start = 12.dp).weight(1f)) {
                    Text(stringResource(title), style = MaterialTheme.typography.bodyLarge)
                    Text(
                        stringResource(detail),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (sheet.issue == OctoFixIssue.WrongVersion) {
            Text(stringResource(Res.string.octo_fix_mismatch_prompt), style = MaterialTheme.typography.bodyMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OctoWrongVersion.entries.forEach { kind ->
                    FilterChip(
                        selected = sheet.mismatch == kind,
                        onClick = { OctoSongFix.selectMismatch(kind) },
                        label = { Text(stringResource(kind.label())) },
                        enabled = !sheet.submitting,
                    )
                }
            }
        }
        if (sheet.requestsFix) {
            OutlinedTextField(
                value = sheet.note,
                onValueChange = OctoSongFix::updateNote,
                label = { Text(stringResource(Res.string.octo_fix_request_note)) },
                enabled = !sheet.submitting,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
    if (sheet.submitting) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    if (sheet.failed) {
        Text(
            sheet.message ?: stringResource(Res.string.octo_fix_submit_failed),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
}

@Composable
private fun putBackSummary(putBack: OctoSongFixPutBack): String {
    putBack.summary
        ?.trim()
        ?.takeIf(String::isNotEmpty)
        ?.let { return it }
    val was = putBack.wasSummary?.trim()?.takeIf(String::isNotEmpty)
    val now = putBack.nowSummary?.trim()?.takeIf(String::isNotEmpty)
    return when {
        was != null && now != null -> stringResource(Res.string.octo_fix_put_back_was_now, was, now)
        was != null -> stringResource(Res.string.octo_fix_put_back_was, was)
        else -> stringResource(Res.string.octo_fix_put_back_default)
    }
}

private fun OctoFixIssue.words(): Pair<StringResource, StringResource> =
    when (this) {
        OctoFixIssue.Instrumental -> Res.string.octo_fix_issue_instrumental to Res.string.octo_fix_issue_instrumental_detail
        OctoFixIssue.WrongVersion -> Res.string.octo_fix_issue_wrong_version to Res.string.octo_fix_issue_wrong_version_detail
        OctoFixIssue.QualityGlitch -> Res.string.octo_fix_issue_quality to Res.string.octo_fix_issue_quality_detail
    }

private fun OctoWrongVersion.label(): StringResource =
    when (this) {
        OctoWrongVersion.Clean -> Res.string.octo_fix_mismatch_clean
        OctoWrongVersion.LiveOrAcoustic -> Res.string.octo_fix_mismatch_live
        OctoWrongVersion.RemixOrSpeed -> Res.string.octo_fix_mismatch_remix
        OctoWrongVersion.DifferentSong -> Res.string.octo_fix_mismatch_different
    }

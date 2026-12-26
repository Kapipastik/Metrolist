/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.videoexport

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.video_export_cancel
import com.metrolist.shared.generated.resources.video_export_cancelled
import com.metrolist.shared.generated.resources.video_export_close
import com.metrolist.shared.generated.resources.video_export_decoding
import com.metrolist.shared.generated.resources.video_export_done
import com.metrolist.shared.generated.resources.video_export_downloading
import com.metrolist.shared.generated.resources.video_export_encoding
import com.metrolist.shared.generated.resources.video_export_failed
import com.metrolist.shared.generated.resources.video_export_preparing
import com.metrolist.shared.generated.resources.video_export_saving
import com.metrolist.shared.generated.resources.video_export_title
import org.jetbrains.compose.resources.stringResource

/** Progress dialog for the "Save as video" export; rendered once at the app root. */
@Composable
fun VideoExportDialogHost() {
    val state = VideoExportController.state.value ?: return

    val title = stringResource(Res.string.video_export_title)
    val stageText =
        when (state.stage) {
            VideoExportStage.PREPARING -> stringResource(Res.string.video_export_preparing)
            VideoExportStage.DOWNLOADING_AUDIO -> stringResource(Res.string.video_export_downloading)
            VideoExportStage.DECODING_AUDIO -> stringResource(Res.string.video_export_decoding)
            VideoExportStage.ENCODING -> stringResource(Res.string.video_export_encoding)
            VideoExportStage.SAVING -> stringResource(Res.string.video_export_saving)
            VideoExportStage.DONE -> stringResource(Res.string.video_export_done)
            VideoExportStage.CANCELLED -> stringResource(Res.string.video_export_cancelled)
            VideoExportStage.FAILED -> stringResource(Res.string.video_export_failed, state.error ?: "")
        }
    val confirmText =
        if (state.isRunning) {
            stringResource(Res.string.video_export_cancel)
        } else {
            stringResource(Res.string.video_export_close)
        }

    AlertDialog(
        onDismissRequest = { VideoExportController.dismiss() },
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                if (state.isRunning) {
                    LinearProgressIndicator(
                        progress = { state.fraction.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Text(stageText)
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (state.isRunning) {
                        VideoExportController.cancel()
                    } else {
                        VideoExportController.dismiss()
                    }
                },
            ) {
                Text(confirmText)
            }
        },
    )
}

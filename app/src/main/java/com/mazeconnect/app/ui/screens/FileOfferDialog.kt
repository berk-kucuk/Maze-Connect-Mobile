package com.mazeconnect.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.unit.dp
import com.mazeconnect.app.ui.components.MazeButton
import com.mazeconnect.app.ui.components.MazeLabel
import com.mazeconnect.app.ui.theme.LocalMazeColors
import com.mazeconnect.app.ui.theme.MazeColors
import com.mazeconnect.core.PendingFileOffer

/**
 * The prompt for an incoming file.
 *
 * An incoming file is never accepted automatically, on either end. The
 * filename shown here is the sender's, unmodified — it is what they claim,
 * and the user should see exactly that. What actually gets written is a
 * sanitised single-component name inside the inbox, which is why showing the
 * raw one here is safe as well as honest.
 *
 * Deliberately not dismissible by tapping outside: an accidental tap should
 * not silently decline a file someone is waiting to send.
 */
@Composable
fun FileOfferDialog(
    offer: PendingFileOffer,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
    /** Every waiting file of [offer]'s batch, [offer] included. */
    batch: List<PendingFileOffer> = listOf(offer),
    /** Offers waiting beyond this batch, from any computer. */
    othersWaiting: Int = 0,
    onAcceptAll: () -> Unit = onAccept,
    /** Accept, and stop asking for files from this computer. */
    onAlwaysAccept: (() -> Unit)? = null,
) {
    val many = batch.size > 1 || offer.batchCount > 1
    val announced = maxOf(batch.size, offer.batchCount)
    val bytes = if (offer.batchCount > batch.size) offer.batchBytes else batch.sumOf { it.sizeBytes }
    val colors = LocalMazeColors.current

    Box(
        Modifier.fillMaxSize().background(MazeColors.Void.copy(alpha = 0.88f)),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .padding(32.dp)
                .border(1.dp, colors.hairline, RectangleShape)
                .background(MaterialTheme.colorScheme.surface)
                .padding(24.dp)
                // Swallows taps so the backdrop cannot dismiss this.
                .clickable(indication = null, interactionSource = null) {},
        ) {
            MazeLabel(if (many) "Incoming files" else "Incoming file")
            Spacer(Modifier.height(12.dp))
            // A picture shows itself before it is accepted: the preview the
            // computer sent with the offer. Nothing is written until Accept.
            offer.thumbnail?.takeIf { !many }?.let { jpeg ->
                com.mazeconnect.app.ui.components.PreviewImage(
                    jpeg = jpeg,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 280.dp)
                        .border(1.dp, colors.hairline, RectangleShape),
                )
                Spacer(Modifier.height(14.dp))
            }
            Text(
                text = if (many) "$announced files" else
                    (if (offer.relativeDir.isEmpty()) offer.filename
                     else offer.relativeDir + "/" + offer.filename),
                style = MaterialTheme.typography.titleLarge,
                color = MazeColors.Paper,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "${humanSize(if (many) bytes else offer.sizeBytes)} · from ${offer.deviceName}",
                style = MaterialTheme.typography.labelSmall,
                color = colors.dim,
            )
            if (many) {
                Spacer(Modifier.height(10.dp))
                // A few names, so the user knows what the batch is.
                batch.take(5).forEach {
                    Text(
                        text = (if (it.relativeDir.isEmpty()) "" else it.relativeDir + "/") + it.filename,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.dim,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                }
                if (announced > 5) {
                    Text(
                        text = "and ${announced - 5} more",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.dim,
                    )
                }
            }
            if (othersWaiting > 0) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "$othersWaiting more waiting after this",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.dim,
                )
            }
            Spacer(Modifier.height(20.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MazeButton("Decline", onDecline, primary = false, modifier = Modifier.weight(1f))
                MazeButton(if (many) "Accept all" else "Accept", onAccept, modifier = Modifier.weight(1f))
            }
            if (othersWaiting > 0) {
                Spacer(Modifier.height(10.dp))
                MazeButton(
                    "Accept everything waiting", onAcceptAll, primary = false,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (onAlwaysAccept != null) {
                Spacer(Modifier.height(10.dp))
                MazeButton(
                    "Always accept from ${offer.deviceName}", onAlwaysAccept, primary = false,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

internal fun humanSize(bytes: Long): String = when {
    bytes >= 1_000_000_000 -> "%.1f GB".format(bytes / 1_000_000_000.0)
    bytes >= 1_000_000 -> "%.1f MB".format(bytes / 1_000_000.0)
    bytes >= 1_000 -> "%.0f kB".format(bytes / 1_000.0)
    else -> "$bytes B"
}

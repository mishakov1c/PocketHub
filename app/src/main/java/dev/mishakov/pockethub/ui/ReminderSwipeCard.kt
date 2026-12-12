package dev.mishakov.pockethub.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import dev.mishakov.pockethub.ui.theme.HubCard
import dev.mishakov.pockethub.ui.theme.HubColors
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.OutlineIcon

@Composable
internal fun ReminderSwipeCard(
    revealed: Boolean,
    onRevealChange: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val actionWidth = 56.dp
    val density = LocalDensity.current
    val revealWidth = with(density) { (actionWidth * 2).toPx() }
    var dragging by remember { mutableStateOf(false) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    val settledOffset by animateFloatAsState(
        if (dragging) dragOffset else if (revealed) -revealWidth else 0f,
        animationSpec = if (dragging) snap() else tween(),
        label = "reminder actions"
    )
    val currentOffset by rememberUpdatedState(settledOffset)
    val currentRevealed by rememberUpdatedState(revealed)
    val changeReveal by rememberUpdatedState(onRevealChange)
    Box(
        modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).pointerInput(revealWidth) {
            detectHorizontalDragGestures(
                onDragStart = {
                    dragOffset = currentOffset
                    dragging = true
                },
                onDragEnd = {
                    val threshold = revealWidth * if (currentRevealed) 0.65f else 0.35f
                    changeReveal(dragOffset < -threshold)
                    dragging = false
                },
                onDragCancel = { dragging = false }
            ) { _, amount ->
                dragOffset = (dragOffset + amount).coerceIn(-revealWidth, 0f)
            }
        }
    ) {
        Box(Modifier.matchParentSize(), contentAlignment = Alignment.CenterEnd) {
            if (revealed || dragging || settledOffset < -0.5f) {
                Row(horizontalArrangement = Arrangement.End) {
                    listOf(
                        Triple(HubIcon.EDIT, "Изменить", onEdit),
                        Triple(HubIcon.DELETE, "Удалить", onDelete)
                    ).forEach { (icon, label, action) ->
                        val delete = icon == HubIcon.DELETE
                        Box(
                            Modifier.width(actionWidth).fillMaxHeight().heightIn(min = 48.dp)
                                .testTag(if (delete) "reminder-swipe-delete" else "reminder-swipe-edit")
                                .background(if (delete) HubColors.destructiveAction else HubColors.action)
                                .then(if (revealed && !dragging) {
                                    Modifier.clickable(role = Role.Button, onClick = action)
                                } else {
                                    Modifier.clearAndSetSemantics {}
                                }),
                            contentAlignment = Alignment.Center
                        ) {
                            OutlineIcon(
                                icon, label,
                                Color.White
                            )
                        }
                    }
                }
            }
        }
        HubCard(
            Modifier.fillMaxWidth()
                // Translate the full-size foreground without changing its measurement.
                .absoluteOffset { IntOffset((if (dragging) dragOffset else settledOffset).roundToInt(), 0) }
                .semantics(mergeDescendants = true) {
                    customActions = listOf(
                        CustomAccessibilityAction("Изменить") { onEdit(); true },
                        CustomAccessibilityAction("Удалить") { onDelete(); true }
                    )
                },
        ) {
            content()
        }
    }
}

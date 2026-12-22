package com.lecturenote.app.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lecturenote.app.data.SegmentEntity
import com.lecturenote.app.ui.theme.Palette
import kotlinx.coroutines.delay

/**
 * Shared ultra-minimalist tablet workspace:
 * - Optional Left Edge Drawer (live interim transcription), two-state snap (0 or 1/3 width)
 * - Center finalized sentence list (scrollable; auto-returns to live bottom after 3s idle)
 * - Right Edge Drawer (Traditional Chinese translation), two-state snap (0 or 1/3 width),
 *   strictly row-aligned & vertically synced with the center list with NO independent vertical scroll.
 */
@Composable
fun SyncedTranscriptWorkspace(
    segments: List<SegmentEntity>,
    modifier: Modifier = Modifier,
    showLeftDrawer: Boolean = false,
    interimText: String = "",
    emptyLeftHint: String = "",
    rightOpen: Boolean = false,
    onRightOpenChange: (Boolean) -> Unit = {},
    autoFollowBottom: Boolean = false,
    recentlyRevisedIds: Set<Long> = emptySet(),
    activeSegmentIndex: Int? = null,
    onSegmentClick: ((SegmentEntity) -> Unit)? = null
) {
    val density = LocalDensity.current
    val listState = rememberLazyListState()
    val isListDragged by listState.interactionSource.collectIsDraggedAsState()

    var leftOpen by remember { mutableStateOf(false) }
    var leftDragOffsetPx by remember { mutableFloatStateOf(0f) }
    var isDraggingLeft by remember { mutableStateOf(false) }

    var rightDragOffsetPx by remember { mutableFloatStateOf(0f) }
    var isDraggingRight by remember { mutableStateOf(false) }

    // Track whether the user manually scrolled away from the live bottom
    var userScrolledAway by remember { mutableStateOf(false) }

    LaunchedEffect(listState.isScrollInProgress, isListDragged) {
        if (!autoFollowBottom) return@LaunchedEffect
        if (isListDragged || listState.isScrollInProgress) {
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            val atBottom = segments.isEmpty() || lastVisible >= segments.lastIndex
            if (!atBottom) {
                userScrolledAway = true
            }
        } else if (userScrolledAway) {
            // Auto-return to current live sentence after 3 seconds of inactivity
            delay(3_000L)
            userScrolledAway = false
            if (segments.isNotEmpty()) {
                listState.animateScrollToItem(segments.size)
            }
        }
    }

    val lastUpdatedAt = segments.lastOrNull()?.updatedAt ?: 0L
    LaunchedEffect(segments.size, lastUpdatedAt, autoFollowBottom, userScrolledAway) {
        if (autoFollowBottom && !userScrolledAway && segments.isNotEmpty()) {
            listState.animateScrollToItem(segments.size)
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(Palette.Background)
    ) {
        val totalWidthPx = with(density) { maxWidth.toPx() }
        val maxDrawerPx = (totalWidthPx / 3f).coerceAtLeast(1f)

        val targetLeftPx = if (showLeftDrawer) {
            if (isDraggingLeft) leftDragOffsetPx.coerceIn(0f, maxDrawerPx)
            else if (leftOpen) maxDrawerPx else 0f
        } else 0f

        val targetRightPx = if (isDraggingRight) {
            rightDragOffsetPx.coerceIn(0f, maxDrawerPx)
        } else if (rightOpen) {
            maxDrawerPx
        } else {
            0f
        }

        val animatedLeftDp by animateDpAsState(
            targetValue = with(density) { targetLeftPx.toDp() },
            animationSpec = if (isDraggingLeft) spring(stiffness = Spring.StiffnessHigh)
            else spring(stiffness = Spring.StiffnessMediumLow),
            label = "leftDrawerWidth"
        )

        val animatedRightDp by animateDpAsState(
            targetValue = with(density) { targetRightPx.toDp() },
            animationSpec = if (isDraggingRight) spring(stiffness = Spring.StiffnessHigh)
            else spring(stiffness = Spring.StiffnessMediumLow),
            label = "rightDrawerWidth"
        )

        val leftDragState = rememberDraggableState { delta ->
            if (!isDraggingLeft) {
                isDraggingLeft = true
                leftDragOffsetPx = if (leftOpen) maxDrawerPx else 0f
            }
            leftDragOffsetPx = (leftDragOffsetPx + delta).coerceIn(0f, maxDrawerPx)
        }

        val rightDragState = rememberDraggableState { delta ->
            if (!isDraggingRight) {
                isDraggingRight = true
                rightDragOffsetPx = if (rightOpen) maxDrawerPx else 0f
            }
            // Dragging left (-delta) opens the right drawer
            rightDragOffsetPx = (rightDragOffsetPx - delta).coerceIn(0f, maxDrawerPx)
        }

        val snapLeft: () -> Unit = {
            if (isDraggingLeft) {
                leftOpen = leftDragOffsetPx >= maxDrawerPx * 0.45f
                isDraggingLeft = false
            }
        }

        val snapRight: () -> Unit = {
            if (isDraggingRight) {
                val shouldOpen = rightDragOffsetPx >= maxDrawerPx * 0.45f
                isDraggingRight = false
                if (shouldOpen != rightOpen) {
                    onRightOpenChange(shouldOpen)
                }
            }
        }

        Row(modifier = Modifier.fillMaxSize()) {
            // LEFT EDGE DRAWER: Live interim transcription (no header, no borders)
            if (showLeftDrawer) {
                Box(
                    modifier = Modifier
                        .width(animatedLeftDp)
                        .fillMaxHeight()
                        .background(Palette.DrawerSurface)
                        .draggable(
                            orientation = Orientation.Horizontal,
                            state = leftDragState,
                            onDragStopped = { snapLeft() }
                        )
                ) {
                    if (animatedLeftDp > 48.dp) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 28.dp, vertical = 28.dp),
                            contentAlignment = Alignment.TopStart
                        ) {
                            val displayLeft = interimText.ifBlank { emptyLeftHint }
                            if (displayLeft.isNotEmpty()) {
                                Text(
                                    text = displayLeft,
                                    style = MaterialTheme.typography.bodyLarge.copy(
                                        color = if (interimText.isNotBlank()) Palette.TextInterim else Palette.TextMuted
                                    )
                                )
                            }
                        }
                    }

                    // Hairline divider
                    if (animatedLeftDp > 1.dp) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.CenterEnd)
                                .width(1.dp)
                                .fillMaxHeight()
                                .background(Palette.Hairline)
                        )
                    }
                }
            }

            // CENTER + RIGHT SYNCHRONIZED AREA (single LazyColumn guarantees 1:1 vertical sync)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            ) {
                // Subtle right drawer background band (stays visually calm behind aligned rows)
                if (animatedRightDp > 1.dp) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .width(animatedRightDp)
                            .fillMaxHeight()
                            .background(Palette.DrawerSurface)
                    )
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .padding(end = animatedRightDp)
                            .width(1.dp)
                            .fillMaxHeight()
                            .background(Palette.Hairline)
                    )
                }

                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(top = 20.dp, bottom = 24.dp)
                ) {
                    itemsIndexed(
                        items = segments,
                        key = { _, seg -> seg.id }
                    ) { _, seg ->
                        val isRevised = seg.id in recentlyRevisedIds
                        val isPlaying = activeSegmentIndex == seg.segmentIndex
                        val bgColor by animateColorAsState(
                            targetValue = when {
                                isPlaying -> Palette.PlayingHighlight
                                isRevised -> Palette.RevisedHighlight
                                else -> Color.Transparent
                            },
                            label = "rowHighlight"
                        )

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(bgColor)
                                .then(
                                    if (onSegmentClick != null) {
                                        Modifier.clickable(
                                            interactionSource = remember { MutableInteractionSource() },
                                            indication = null
                                        ) { onSegmentClick(seg) }
                                    } else {
                                        Modifier
                                    }
                                )
                        ) {
                            // Center finalized sentence
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(horizontal = 32.dp, vertical = 12.dp)
                            ) {
                                Text(
                                    text = seg.text,
                                    style = MaterialTheme.typography.bodyLarge
                                )
                            }

                            // Synchronized right translation cell (width animates smoothly 0 -> 1/3)
                            if (animatedRightDp > 1.dp) {
                                Box(
                                    modifier = Modifier
                                        .width(animatedRightDp)
                                        .padding(
                                            start = if (animatedRightDp > 48.dp) 30.dp else 0.dp,
                                            end = if (animatedRightDp > 48.dp) 24.dp else 0.dp,
                                            top = 12.dp,
                                            bottom = 12.dp
                                        )
                                ) {
                                    if (animatedRightDp > 48.dp) {
                                        val trans = seg.translation
                                        if (!trans.isNullOrBlank()) {
                                            Text(
                                                text = trans,
                                                style = MaterialTheme.typography.bodyMedium
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Bottom anchor item guarantees scrolling to `segments.size` reveals full last row
                    item(key = "bottom_anchor") {
                        Spacer(modifier = Modifier.height(1.dp))
                    }
                }

                // Right drawer gesture overlay: allows horizontal drag to close, blocks independent vertical scroll
                if (animatedRightDp > 2.dp) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .width(animatedRightDp)
                            .fillMaxHeight()
                            .pointerInput(Unit) {
                                awaitPointerEventScope {
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        event.changes.forEach { change ->
                                            val dy = kotlin.math.abs(change.position.y - change.previousPosition.y)
                                            val dx = kotlin.math.abs(change.position.x - change.previousPosition.x)
                                            if (dy > dx && dy > 0f) {
                                                change.consume()
                                            }
                                        }
                                    }
                                }
                            }
                            .draggable(
                                orientation = Orientation.Horizontal,
                                state = rightDragState,
                                onDragStopped = { snapRight() }
                            )
                    )
                }

                // Right edge pull-to-open strip + minimalist handle pill centered on divider seam
                val rightHandleClosed = animatedRightDp < 24.dp
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = (animatedRightDp - 18.dp).coerceAtLeast(0.dp))
                        .width(36.dp)
                        .fillMaxHeight()
                        .draggable(
                            orientation = Orientation.Horizontal,
                            state = rightDragState,
                            onDragStopped = { snapRight() }
                        ),
                    contentAlignment = if (rightHandleClosed) Alignment.CenterEnd else Alignment.Center
                ) {
                    HandlePill(
                        modifier = if (rightHandleClosed) Modifier.padding(end = 6.dp) else Modifier,
                        height = 48.dp
                    )
                }
            }
        }

        // Left edge pull-to-open/close strip + minimalist handle pill centered on divider seam
        if (showLeftDrawer) {
            val leftHandleClosed = animatedLeftDp < 24.dp
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = (animatedLeftDp - 18.dp).coerceAtLeast(0.dp))
                    .width(36.dp)
                    .fillMaxHeight()
                    .draggable(
                        orientation = Orientation.Horizontal,
                        state = leftDragState,
                        onDragStopped = { snapLeft() }
                    ),
                contentAlignment = if (leftHandleClosed) Alignment.CenterStart else Alignment.Center
            ) {
                HandlePill(
                    modifier = if (leftHandleClosed) Modifier.padding(start = 6.dp) else Modifier,
                    height = 48.dp
                )
            }
        }
    }
}

@Composable
private fun HandlePill(
    modifier: Modifier = Modifier,
    height: Dp = 44.dp
) {
    Box(
        modifier = modifier
            .width(3.dp)
            .height(height)
            .clip(RoundedCornerShape(50))
            .background(Palette.Handle)
    )
}

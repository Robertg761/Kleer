@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package app.kleer.account

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.coerceIn
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.kleer.core.account.KleerProfile
import app.kleer.ui.*
import kotlinx.coroutines.delay

/** Avatar colours, by the index the account service stores (0..7). Dark text reads on every one. */
val ProfileColors = listOf(
    Color(0xFF77E2BB), Color(0xFF8CB8FF), Color(0xFFFF9A7A), Color(0xFFF4C152),
    Color(0xFFB79CFF), Color(0xFFFF8FC7), Color(0xFF6FD3F2), Color(0xFFC4E27A))
private val ColorNames = listOf("Mint", "Blue", "Coral", "Amber", "Violet", "Pink", "Sky", "Lime")

fun profileColor(index: Int): Color = ProfileColors[Math.floorMod(index, ProfileColors.size)]

/** A profile's round avatar: its colour, lit a little from above, and its first letter. */
@Composable fun ProfileAvatar(name: String, color: Int, size: Dp, modifier: Modifier = Modifier) {
    val base = profileColor(color)
    val fill = remember(base) { Brush.verticalGradient(listOf(lerp(base, Color.White, .24f), base, lerp(base, Color.Black, .12f))) }
    Box(modifier.size(size).clip(CinemaShapes.Circle).background(fill).clearAndSetSemantics { },
        contentAlignment = Alignment.Center) {
        androidx.compose.material3.Text(ProfilesController.initial(name), color = CinemaColors.OnLight,
            fontSize = (size.value * .42f).sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

/** Room around a tile's avatar: the focus ring and the lift are drawn inside it, so neither is ever clipped. */
private val TilePad = 14.dp
private const val ADD = "\u0000add"
private const val ACTION = "\u0000action"

/**
 * "Who's watching?" and the profile editors. [onChosen] runs once the device watches as the picked profile: true
 * after a switch, false when it was the profile already in use. [beforeSwitch] runs just before a switch starts.
 * [onLeave] closes "Who's watching?" (null: it can't be left, only answered).
 */
@Composable fun ProfilesScreen(controller: ProfilesController, onChosen: (switched: Boolean) -> Unit, beforeSwitch: () -> Unit = {},
    onLeave: (() -> Unit)?) {
    val state by controller.state.collectAsState()
    val motion = LocalMotion.current
    Box(Modifier.fillMaxSize().background(CinemaColors.Canvas).testTag("profiles-screen")) {
        // The tiles and an editor are two screens: the editor comes forward over the tiles and Back plays it in reverse,
        // the way panes change everywhere else. Each keeps its own scroll position.
        AnimatedContent(state.step as? ProfilesStep.Edit, Modifier.fillMaxSize(), label = "profiles step",
            contentKey = { edit -> if (edit == null) "tiles" else "edit:${edit.profile?.id ?: "new"}" },
            transitionSpec = { stepTransition(reduced = motion.reduced) }) { edit ->
            val exiting = isExiting()
            Box(Modifier.fillMaxSize().inert(exiting)) {
                val asking = state.pinFor
                if (edit == null && asking != null) app.kleer.features.kids.PinPad("Enter ${asking.name}'s PIN", state.pinMessage,
                    onPin = controller::enterPin, onCancel = controller::cancelPin)
                else if (edit == null) Tiles(controller, frozenWhileExiting(state), onChosen, beforeSwitch, onLeave, live = !exiting)
                else Editor(controller, state, edit.profile, live = !exiting)
            }
        }
    }
}

private fun AnimatedContentTransitionScope<ProfilesStep.Edit?>.stepTransition(reduced: Boolean): ContentTransform {
    val forward = targetState != null
    val transform = if (reduced) fadeIn(tween(100)) togetherWith fadeOut(tween(60))
    else (fadeIn(tween(Motion.Medium, Motion.Micro, Motion.Decelerate)) +
        scaleIn(tween(Motion.Long, Motion.Micro, Motion.Decelerate), initialScale = if (forward) .96f else 1.04f)) togetherWith
        (fadeOut(tween(Motion.Micro, easing = Motion.Linear)) +
            scaleOut(tween(Motion.Short, easing = Motion.Accelerate), targetScale = if (forward) 1.04f else .96f))
    return transform.using(null).apply { targetContentZIndex = if (forward) 1f else 0f }
}

/** A focus lift and a ring just outside a round picture. [ring] is how much of the ring shows without focus (a selected colour). */
private fun Modifier.liftAndRing(lift: () -> Float, scale: Float, ring: Float = 0f): Modifier = this
    .graphicsLayer { val s = 1f + (scale - 1f) * lift(); scaleX = s; scaleY = s }
    .drawBehind {
        val alpha = maxOf(lift(), ring).coerceIn(0f, 1f)
        if (alpha > .01f) {
            val stroke = 3.dp.toPx()
            drawCircle(CinemaColors.FocusFill, size.minDimension / 2 + 4.dp.toPx() + stroke / 2, alpha = alpha, style = Stroke(stroke))
        }
    }

@Composable private fun Tiles(c: ProfilesController, state: ProfilesUiState, onChosen: (Boolean) -> Unit, beforeSwitch: () -> Unit,
    onLeave: (() -> Unit)?, live: Boolean) {
    val tv = LocalTelevision.current
    val managing = state.step == ProfilesStep.Manage
    val profiles = state.list.profiles
    val showAdd = state.canAdd && profiles.isNotEmpty()
    val keys = profiles.map { it.id } + listOfNotNull(ADD.takeIf { showAdd })
    val requesters = remember { mutableMapOf<String, FocusRequester>() }
    val action = remember { FocusRequester() }
    // Where focus is on this screen now, and the tile it was on last: Up from the button goes back to that tile.
    var focusedKey by remember { mutableStateOf<String?>(null) }
    var lastTile by remember { mutableStateOf<String?>(null) }
    fun Modifier.tracksFocus(key: String) = onFocusChanged {
        if (it.isFocused) { focusedKey = key; if (key != ACTION) lastTile = key } else if (focusedKey == key) focusedKey = null
    }

    // A remote lands where the viewer came from: the profile in use, the tile just edited or added, the Add tile.
    val target = when (val focus = state.focus) {
        is ProfilesFocus.Tile -> focus.id.takeIf { it in keys } ?: keys.firstOrNull()
        ProfilesFocus.Add -> ADD.takeIf { showAdd } ?: keys.firstOrNull()
        ProfilesFocus.Action -> ACTION
        null -> null
    }
    if (tv && live) LaunchedEffect(state.focusRequest, target) {
        val key = target ?: return@LaunchedEffect
        var reached = false
        // The screen may still be coming in over the one that is leaving, and a request made too early is dropped:
        // keep offering until the tile has it, and give it back if the change of screens takes it away again.
        repeat(18) {
            withFrameNanos { }
            if (focusedKey == key) reached = true
            if (focusedKey == null || !reached) runCatching { (if (key == ACTION) action else requesters.getValue(key)).requestFocus() }
            delay(40)
        }
    }

    // A message never moves the tiles: it floats over the bottom of the screen and leaves by itself.
    val message = state.message?.takeIf { !state.loadFailed }
    LaunchedEffect(message) { if (message != null) { delay(6_000); c.clearMessage() } }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = tv || maxWidth >= 600.dp
        val compactHeight = !tv && maxHeight < 480.dp
        val gutter = if (tv) 48.dp else 20.dp
        val count = keys.size.coerceAtLeast(1)
        // One row on a television or a phone on its side; a phone held upright gets rows of three (two by two for four).
        val columns = when { wide -> count; count == 4 -> 2; else -> count.coerceAtMost(3) }
        val gap = when { tv -> if (count <= 4) 28.dp else 16.dp; wide -> 12.dp; else -> 8.dp }
        val avatar = if (tv) (if (count <= 4) 116.dp else 96.dp)
            else ((maxWidth - gutter * 2 - gap * (columns - 1)) / columns - TilePad * 2).coerceIn(56.dp, 96.dp)
        val viewport = maxHeight
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            Column(Modifier.fillMaxWidth().heightIn(min = viewport)
                // On a television the tiles sit a little above the middle, which leaves the bottom edge for a message.
                .padding(start = gutter, end = gutter, top = if (tv) 20.dp else if (compactHeight) 12.dp else 56.dp, bottom = if (tv) 60.dp else 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                if (!compactHeight) { KleerMark(if (tv) 26.dp else 24.dp); Spacer(Modifier.height(if (tv) 14.dp else 18.dp)) }
                CinemaText(if (managing) "Manage profiles" else "Who's watching?", heading = true,
                    style = if (tv) CinemaStyle.Display else CinemaStyle.Headline, textAlign = TextAlign.Center)
                Spacer(Modifier.height(8.dp))
                // One line that is always there, so the tiles never jump when it has something to say.
                val switching = profiles.firstOrNull { it.id == state.switchingTo }
                CinemaText(when {
                    switching != null -> "Switching to ${switching.name}…"
                    managing -> "Choose a profile to rename it, change its color or delete it."
                    state.mustChoose -> "The profile this device was using was deleted. Choose who's watching."
                    else -> " "
                }, Modifier.widthIn(max = 560.dp).semantics { liveRegion = LiveRegionMode.Polite }, muted = true,
                    style = CinemaStyle.BodyM, textAlign = TextAlign.Center)
                Spacer(Modifier.height(if (tv) 18.dp else if (compactHeight) 8.dp else 24.dp))
                if (profiles.isEmpty()) {
                    if (state.loadFailed) {
                        CinemaText(state.message?.text ?: "Profiles couldn't be loaded.", Modifier.widthIn(max = 460.dp).testTag("profiles-message"),
                            style = CinemaStyle.BodyL, textAlign = TextAlign.Center)
                        Spacer(Modifier.height(20.dp))
                        CinemaButton("Try again", { c.retry() }, Modifier.focusRequester(action).tracksFocus(ACTION), variant = ButtonVariant.Primary)
                    } else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        CircularProgressIndicator(Modifier.size(20.dp), color = CinemaColors.Accent, strokeWidth = 2.dp)
                        CinemaText("Loading profiles…", muted = true, style = CinemaStyle.BodyM)
                    }
                } else {
                    Column(Modifier.focusProperties { enter = { lastTile?.takeIf { it in keys }?.let { requesters[it] } ?: FocusRequester.Default } }
                        .focusGroup(), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(if (tv) 12.dp else 8.dp)) {
                        keys.chunked(columns).forEach { row ->
                            Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                                row.forEach { key ->
                                    val place = Modifier.focusRequester(requesters.getOrPut(key) { FocusRequester() }).tracksFocus(key)
                                    // While one profile is being switched to, the others step back.
                                    val dimmed = state.switchingTo != null && state.switchingTo != key
                                    val p = profiles.firstOrNull { it.id == key }
                                    if (p == null) Tile("Add profile", avatar, place.testTag("profile-add"), description = "Add profile",
                                        clickLabel = "Add a profile", dimmed = dimmed, quiet = true, onPress = { c.add() }) {
                                        Box(Modifier.fillMaxSize().clip(CinemaShapes.Circle).background(CinemaColors.Surface2)
                                            .border(2.dp, CinemaColors.OutlineStrong, CinemaShapes.Circle), contentAlignment = Alignment.Center) {
                                            Icon(Icons.Default.Add, null, Modifier.size(avatar * .36f), tint = CinemaColors.TextSecondary)
                                        }
                                    } else {
                                        val current = p.id == state.list.current
                                        // At start nobody is watching yet, so the profile used last is only where focus begins.
                                        val watching = current && !managing && !state.gate
                                        Tile(p.name, avatar, place.testTag("profile-${p.name}"), description = p.name,
                                            clickLabel = if (managing) "Edit ${p.name}" else "Watch as ${p.name}",
                                            caption = if (watching) "Watching now" else null, state = if (watching) "Watching now" else null,
                                            dimmed = dimmed, working = state.switchingTo == p.id,
                                            onPress = { if (managing) c.edit(p) else c.choose(p.id, beforeSwitch, onChosen) }) {
                                            ProfileAvatar(p.name, p.color, avatar)
                                            // Managing: a pencil on the avatar's edge says OK (or a tap) opens the editor.
                                            EditBadge(managing, avatar, Modifier.align(Alignment.BottomEnd))
                                        }
                                    }
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(if (tv) 14.dp else if (compactHeight) 8.dp else 24.dp))
                    // One button for both: it keeps its place and its focus, so OK twice is Manage and back again.
                    CinemaButton(if (managing) "Done" else "Manage profiles", { if (managing) c.doneManaging() else c.manage() },
                        Modifier.focusRequester(action).tracksFocus(ACTION)
                            .focusProperties { left = FocusRequester.Cancel; right = FocusRequester.Cancel }.testTag("profiles-action"),
                        icon = if (managing) Icons.Default.Check else Icons.Default.Edit,
                        variant = if (managing) ButtonVariant.Primary else ButtonVariant.Secondary)
                }
            }
        }
        // A phone has no Back key in sight: a way out stays in the corner. A remote uses Back.
        if (!tv) {
            if (managing) CinemaIconButton(Icons.AutoMirrored.Filled.ArrowBack, "Back", { c.back() },
                Modifier.align(Alignment.TopStart).padding(8.dp), variant = ButtonVariant.Ghost)
            else if (onLeave != null) CinemaIconButton(Icons.Default.Close, "Close", onLeave,
                Modifier.align(Alignment.TopStart).padding(8.dp), variant = ButtonVariant.Ghost)
        }
        CinemaToast(message != null, message?.text.orEmpty(),
            Modifier.align(Alignment.BottomCenter).padding(start = 20.dp, end = 20.dp, bottom = if (tv) 27.dp else 20.dp).testTag("profiles-message"),
            tone = when (message?.tone) {
                AccountMessage.Tone.Success -> FeedbackTone.Success
                AccountMessage.Tone.Error -> FeedbackTone.Error
                else -> FeedbackTone.Info
            }, borrowsFocus = false)
    }
}

@Composable private fun EditBadge(visible: Boolean, avatar: Dp, modifier: Modifier) {
    AnimatedVisibility(visible, modifier, enter = fadeIn() + scaleIn(), exit = fadeOut() + scaleOut()) {
        Box(Modifier.size(avatar * .34f).clip(CinemaShapes.Circle).background(CinemaColors.Surface3)
            .border(2.dp, CinemaColors.Canvas, CinemaShapes.Circle), contentAlignment = Alignment.Center) {
            Icon(Icons.Default.Edit, null, Modifier.size(avatar * .17f), tint = CinemaColors.TextPrimary)
        }
    }
}

/**
 * One tile: a round [picture], a name and a caption line. A remote's focus is a white ring around the picture and a
 * small lift, like the big streaming apps, never a slab behind it: the avatar's own colour stays readable.
 */
@Composable private fun Tile(label: String, avatar: Dp, modifier: Modifier, description: String, clickLabel: String,
    caption: String? = null, state: String? = null, dimmed: Boolean = false, working: Boolean = false, quiet: Boolean = false,
    onPress: () -> Unit, picture: @Composable BoxScope.() -> Unit) {
    val tv = LocalTelevision.current
    val motion = LocalMotion.current
    val control = rememberControlState()
    val focused = control.focused && tv
    val lift = animateFloatAsState(if (focused && !working) 1f else 0f, motion.spring(if (focused) Motion.FocusIn else Motion.FocusOut), label = "tile focus")
    val fade = animateFloatAsState(if (dimmed) .32f else 1f, motion.tween(Motion.Short), label = "tile dim")
    Column(modifier.width(avatar + TilePad * 2).graphicsLayer { alpha = fade.value }
        .semantics {
            contentDescription = description
            if (working) stateDescription = "Switching" else if (state != null) stateDescription = state
            onClick(label = clickLabel, action = null)
        }
        .cinemaControl(control, CinemaShapes.L, Color.Transparent, null, true, Role.Button, null, onPress,
            focusScale = 1f, glow = false, busy = working || dimmed)
        .padding(vertical = TilePad), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(avatar).liftAndRing({ lift.value }, scale = 1.08f).then(if (working) Modifier.workingRing() else Modifier),
            contentAlignment = Alignment.Center, content = picture)
        Spacer(Modifier.height(12.dp))
        // The name may use the whole tile, wider than the picture. A word still wider than that would be split
        // mid-word ("Christophe / r"): step down a size instead.
        val type = LocalCinemaType.current
        val measurer = rememberTextMeasurer()
        val room = with(LocalDensity.current) { (avatar + TilePad * 2 - 8.dp).toPx() }
        val nameStyle = remember(label, room, type) {
            val longest = label.split(Regex("\\s+")).maxByOrNull { it.length }.orEmpty()
            listOf(CinemaStyle.TitleS, CinemaStyle.BodyM, CinemaStyle.LabelS).firstOrNull {
                measurer.measure(longest, type.of(it).copy(fontWeight = FontWeight.SemiBold), maxLines = 1, softWrap = false).size.width <= room
            } ?: CinemaStyle.LabelS
        }
        CinemaText(label, Modifier.padding(horizontal = 4.dp), style = nameStyle, maxLines = 2, textAlign = TextAlign.Center, semanticHeading = false,
            weight = if (focused) FontWeight.SemiBold else null,
            color = if (!tv) (if (quiet) CinemaColors.TextSecondary else CinemaColors.TextPrimary)
                else if (focused || working) CinemaColors.TextPrimary else CinemaColors.TextSecondary)
        CinemaText(caption ?: " ", style = CinemaStyle.Caption, maxLines = 1, textAlign = TextAlign.Center, color = CinemaColors.Accent)
    }
}

/** A ring that turns around the avatar being switched to. With animation off it is a still ring. */
@Composable private fun Modifier.workingRing(): Modifier {
    val reduced = LocalMotion.current.reduced
    val turn = if (reduced) null else rememberInfiniteTransition(label = "switching")
        .animateFloat(0f, 360f, infiniteRepeatable(tween(900, easing = LinearEasing)), label = "switching turn")
    return drawBehind {
        val stroke = 3.dp.toPx()
        val inset = -(4.dp.toPx() + stroke / 2)
        val box = androidx.compose.ui.geometry.Size(size.width - inset * 2, size.height - inset * 2)
        val corner = androidx.compose.ui.geometry.Offset(inset, inset)
        drawArc(CinemaColors.FocusFill, 0f, 360f, false, corner, box, alpha = if (turn == null) 1f else .22f, style = Stroke(stroke))
        if (turn != null) drawArc(CinemaColors.FocusFill, turn.value - 90f, 100f, false, corner, box, style = Stroke(stroke, cap = StrokeCap.Round))
    }
}

@Composable private fun Editor(c: ProfilesController, state: ProfilesUiState, profile: KleerProfile?, live: Boolean) {
    val tv = LocalTelevision.current
    val focusManager = LocalFocusManager.current
    var name by remember { mutableStateOf(profile?.name.orEmpty()) }
    // A new profile gets the first colour nobody uses yet.
    var color by remember { mutableIntStateOf(profile?.color?.let { Math.floorMod(it, ProfileColors.size) }
        ?: ProfileColors.indices.firstOrNull { i -> state.list.profiles.none { it.color == i } } ?: 0) }
    var confirming by remember { mutableStateOf(false) }
    var backToDelete by remember { mutableStateOf(false) }
    var within by remember { mutableStateOf(false) }
    val nameFocus = remember { FocusRequester() }
    val saveFocus = remember { FocusRequester() }
    val deleteFocus = remember { FocusRequester() }
    val keepFocus = remember { FocusRequester() }
    val swatchFocus = remember { List(ProfileColors.size) { FocusRequester() } }
    fun keep() { if (!state.busy) { backToDelete = true; confirming = false } }

    // A remote starts on the name; the keyboard opens only when OK is pressed there.
    if (tv && live) LaunchedEffect(Unit) {
        repeat(12) { withFrameNanos { }; if (within) return@LaunchedEffect; runCatching { nameFocus.requestFocus() }; delay(40) }
    }
    // The confirmation opens on the safe answer, and "Keep profile" hands focus back to the button that asked.
    if (tv && live) LaunchedEffect(confirming) {
        withFrameNanos { }
        if (confirming) runCatching { keepFocus.requestFocus() }
        else if (backToDelete) { backToDelete = false; runCatching { deleteFocus.requestFocus() } }
    }
    // Back with the question open answers it "keep" before it leaves the editor.
    BackHandler(enabled = confirming && live && !LocalPaneExiting.current) { keep() }

    val form: @Composable (Modifier, Boolean) -> Unit = { modifier, short ->
        Column(modifier, verticalArrangement = Arrangement.spacedBy(if (tv) 14.dp else 16.dp)) {
            TvSafeTextField(name, { name = ProfilesController.limited(it); c.clearMessage() }, "Name",
                fieldModifier = Modifier.testTag("profile-name").focusProperties { left = FocusRequester.Cancel; right = FocusRequester.Cancel },
                focusRequester = nameFocus, placeholder = "Name", imeAction = ImeAction.Done, input = FieldInput.Name,
                // The keyboard's Done ends typing. It never saves: the colour is still to choose, and Save is the next stop.
                onImeAction = { if (tv) runCatching { saveFocus.requestFocus() } else focusManager.clearFocus() })
            // What is wrong is said right under the name, where the eye already is.
            state.message?.takeIf { live }?.let { message ->
                val error = message.tone == AccountMessage.Tone.Error
                Row(Modifier.testTag("profiles-message"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (error) Icon(Icons.Default.Warning, null, Modifier.size(18.dp), tint = CinemaColors.Error)
                    CinemaText(message.text, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = CinemaStyle.BodyS,
                        color = if (error) CinemaColors.Error else CinemaColors.Accent)
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(if (tv) 10.dp else 12.dp)) {
                CinemaText("Color", style = CinemaStyle.LabelM, color = CinemaColors.TextSecondary)
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    // One row where eight fit, else four and four across the width.
                    val oneRow = tv || maxWidth >= 480.dp
                    val swatch = if (tv) 40.dp else 48.dp
                    Column(Modifier.fillMaxWidth().padding(horizontal = if (tv) 6.dp else 4.dp, vertical = if (tv) 8.dp else 6.dp)
                        // Down from the name (or Up from Save) arrives on the colour in use, wherever it is in the row.
                        .focusProperties { enter = { swatchFocus[color] } }.focusGroup(),
                        verticalArrangement = Arrangement.spacedBy(18.dp)) {
                        ProfileColors.indices.chunked(if (oneRow) ProfileColors.size else 4).forEach { row ->
                            Row(if (oneRow) Modifier else Modifier.fillMaxWidth(),
                                horizontalArrangement = if (oneRow) Arrangement.spacedBy(if (tv) 16.dp else 14.dp) else Arrangement.SpaceBetween) {
                                row.forEach { i -> Swatch(i, selected = i == color, size = swatch, Modifier.focusRequester(swatchFocus[i])) { color = i } }
                            }
                        }
                    }
                }
            }
            if (!confirming) {
                val deletable = profile != null && !profile.main && profile.id != state.list.current
                val save: @Composable (Modifier) -> Unit = { place ->
                    CinemaButton(if (state.busy) "Saving…" else "Save", { c.save(name, color) },
                        place.focusRequester(saveFocus).focusProperties { left = FocusRequester.Cancel; if (!short || !deletable) right = FocusRequester.Cancel }
                            .testTag("profile-save"), variant = ButtonVariant.Primary)
                }
                val delete: @Composable (Modifier) -> Unit = { place ->
                    CinemaButton("Delete profile", { if (!state.busy) confirming = true },
                        place.focusRequester(deleteFocus).focusProperties { right = FocusRequester.Cancel; if (!short) left = FocusRequester.Cancel },
                        variant = ButtonVariant.Danger)
                }
                // A phone on its side has little height: the two buttons share a row so neither is under the fold.
                if (short && deletable) Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) { save(Modifier.weight(1f)); delete(Modifier.weight(1f)) }
                else {
                    save(Modifier.fillMaxWidth())
                    when {
                        profile == null -> Unit
                        profile.main -> CinemaText("The main profile can be renamed but not deleted. It holds what this account watched before profiles.",
                            muted = true, style = CinemaStyle.BodyS)
                        profile.id == state.list.current -> CinemaText("This device is watching as ${profile.name}. Switch to another profile to delete this one.",
                            muted = true, style = CinemaStyle.BodyS)
                        else -> delete(Modifier.fillMaxWidth())
                    }
                }
            } else if (profile != null) {
                // The question takes the buttons' place, so it is on screen whole and nothing below needs scrolling to.
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    CinemaText("Delete ${profile.name}?", style = CinemaStyle.TitleS, semanticHeading = true)
                    CinemaText("Their Continue watching, Library and Watched marks are deleted on every device. This can't be undone.",
                        muted = true, style = CinemaStyle.BodyS)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(if (tv) 20.dp else 12.dp)) {
                    CinemaButton("Keep profile", { keep() }, Modifier.weight(1f).focusRequester(keepFocus)
                        .focusProperties { left = FocusRequester.Cancel })
                    // It stays through the deleting, so a failure leaves focus where it was.
                    CinemaButton(if (state.busy) "Deleting…" else "Delete", { c.remove(profile) },
                        Modifier.weight(1f).focusProperties { right = FocusRequester.Cancel }.testTag("profile-delete"), variant = ButtonVariant.Danger)
                }
            }
        }
    }

    val preview: @Composable (Dp) -> Unit = { size ->
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            ProfileAvatar(name.ifBlank { "?" }, color, size)
            Spacer(Modifier.height(14.dp))
            CinemaText(name.ifBlank { "New profile" }, style = CinemaStyle.TitleM, maxLines = 2, textAlign = TextAlign.Center,
                color = if (name.isBlank()) CinemaColors.TextTertiary else CinemaColors.TextPrimary)
            val note = if (profile?.main == true) "Main profile" else if (profile == null) "Gets its own Continue watching, Library and Watched marks." else null
            if (note != null) {
                Spacer(Modifier.height(4.dp))
                CinemaText(note, muted = true, style = CinemaStyle.BodyS, textAlign = TextAlign.Center)
            }
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().onFocusChanged { within = it.hasFocus }) {
        // A television (or a phone on its side) shows the person on the left and the form on the right, so the whole
        // editor, its errors and the delete question fit one screen with nothing to scroll to.
        val sideBySide = tv || maxWidth >= 600.dp
        val viewport = maxHeight
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            Column(Modifier.fillMaxWidth().heightIn(min = viewport)
                .padding(horizontal = if (tv) 48.dp else 20.dp, vertical = if (tv) 27.dp else 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = if (tv) Arrangement.Center else Arrangement.Top) {
                val pane = Modifier.widthIn(max = if (sideBySide) 820.dp else 520.dp).fillMaxWidth()
                Row(pane, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    CinemaButton("Back", { c.back() }, Modifier.focusProperties { right = FocusRequester.Cancel; down = nameFocus },
                        variant = ButtonVariant.Glass, size = ButtonSize.Compact, icon = Icons.AutoMirrored.Filled.ArrowBack)
                    CinemaText(if (profile == null) "Add profile" else "Edit profile", heading = true, style = CinemaStyle.Headline)
                }
                Spacer(Modifier.height(if (tv) 26.dp else 20.dp))
                if (sideBySide) Row(pane, horizontalArrangement = Arrangement.spacedBy(if (tv) 48.dp else 28.dp)) {
                    Box(Modifier.width(if (tv) 220.dp else 180.dp).padding(top = if (tv) 18.dp else 4.dp), contentAlignment = Alignment.TopCenter) {
                        preview(if (tv) 148.dp else 96.dp)
                    }
                    form(Modifier.weight(1f), !tv)
                } else {
                    preview(104.dp)
                    Spacer(Modifier.height(24.dp))
                    form(pane, false)
                }
            }
        }
    }
}

/** One colour to choose. On a television moving onto a colour chooses it, so the avatar beside the form shows it at once. */
@Composable private fun Swatch(index: Int, selected: Boolean, size: Dp, modifier: Modifier, onChoose: () -> Unit) {
    val tv = LocalTelevision.current
    val motion = LocalMotion.current
    val control = rememberControlState()
    val focused = control.focused && tv
    val lift = animateFloatAsState(if (focused) 1f else 0f, motion.spring(if (focused) Motion.FocusIn else Motion.FocusOut), label = "swatch focus")
    val chosen = animateFloatAsState(if (selected) 1f else 0f, motion.tween(Motion.Short), label = "swatch chosen")
    Box(modifier.size(size).onFocusChanged { if (it.isFocused && tv && !selected) onChoose() }
        .liftAndRing({ lift.value }, scale = 1.14f, ring = chosen.value)
        .semantics { contentDescription = ColorNames[index] }
        .cinemaControl(control, CinemaShapes.Circle, ProfileColors[index], null, true, Role.RadioButton, selected, onChoose, focusScale = 1f, glow = false),
        contentAlignment = Alignment.Center) {
        if (selected) Icon(Icons.Default.Check, null, Modifier.size(size * .5f), tint = CinemaColors.OnLight)
    }
}

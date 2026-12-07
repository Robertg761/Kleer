package app.kleer.account

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.kleer.core.account.KleerProfile
import app.kleer.ui.*

/** Avatar colours, by the index the account service stores (0..7). Dark text reads on every one. */
val ProfileColors = listOf(
    Color(0xFF77E2BB), Color(0xFF8CB8FF), Color(0xFFFF9A7A), Color(0xFFF4C152),
    Color(0xFFB79CFF), Color(0xFFFF8FC7), Color(0xFF6FD3F2), Color(0xFFC4E27A))
private val ColorNames = listOf("Mint", "Blue", "Coral", "Amber", "Violet", "Pink", "Sky", "Lime")

fun profileColor(index: Int): Color = ProfileColors[Math.floorMod(index, ProfileColors.size)]

/** A profile's round avatar: its colour and first letter. */
@Composable fun ProfileAvatar(name: String, color: Int, size: Dp, modifier: Modifier = Modifier) {
    Box(modifier.size(size).clip(CinemaShapes.Circle).background(profileColor(color)).clearAndSetSemantics { },
        contentAlignment = Alignment.Center) {
        androidx.compose.material3.Text(ProfilesController.initial(name), color = CinemaColors.OnLight,
            fontSize = (size.value * .44f).sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, maxLines = 1)
    }
}

/**
 * "Who's watching?" and the profile editors. [onChosen] runs once the device watches as the picked profile;
 * [beforeSwitch] runs just before a switch starts. [onLeave] is Back on "Who's watching?" (null: it can't be left).
 */
@Composable fun ProfilesScreen(controller: ProfilesController, onChosen: () -> Unit, beforeSwitch: () -> Unit = {},
    onLeave: (() -> Unit)?) {
    val state by controller.state.collectAsState()
    val tv = LocalTelevision.current
    Box(Modifier.fillMaxSize().background(CinemaColors.Canvas).testTag("profiles-screen")) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = if (tv) 48.dp else 20.dp, vertical = if (tv) 28.dp else 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            when (val step = state.step) {
                ProfilesStep.Choose, ProfilesStep.Manage -> Tiles(controller, state, step == ProfilesStep.Manage, onChosen, beforeSwitch, onLeave)
                is ProfilesStep.Edit -> key(step.profile?.id ?: "new") { Editor(controller, state, step.profile) }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun Tiles(c: ProfilesController, state: ProfilesUiState, managing: Boolean, onChosen: () -> Unit,
    beforeSwitch: () -> Unit, onLeave: (() -> Unit)?) {
    val tv = LocalTelevision.current
    val profiles = state.list.profiles
    val first = remember { FocusRequester() }
    val firstId = state.list.current?.takeIf { id -> profiles.any { it.id == id } } ?: profiles.firstOrNull()?.id
    LaunchedEffect(managing, firstId) {
        if (tv && firstId != null) { withFrameNanos { }; runCatching { first.requestFocus() } }
    }
    Spacer(Modifier.height(if (tv) 4.dp else 32.dp))
    KleerMark(if (tv) 28.dp else 28.dp)
    Spacer(Modifier.height(if (tv) 14.dp else 20.dp))
    CinemaText(if (managing) "Manage profiles" else "Who's watching?", heading = true,
        style = if (tv) CinemaStyle.Display else CinemaStyle.Headline, textAlign = TextAlign.Center)
    Spacer(Modifier.height(8.dp))
    CinemaText(when {
        managing -> "Pick a profile to rename it, change its colour or delete it."
        state.mustChoose -> "The profile this device was using was deleted. Choose who's watching."
        else -> "Each profile keeps its own Continue watching, Library and Watched marks. Addons are shared."
    }, muted = true, style = CinemaStyle.BodyM, textAlign = TextAlign.Center, modifier = Modifier.widthIn(max = 560.dp))
    Spacer(Modifier.height(if (tv) 26.dp else 32.dp))
    val avatar = if (tv) 100.dp else 84.dp
    FlowRow(Modifier.widthIn(max = if (tv) 1000.dp else 420.dp), horizontalArrangement = Arrangement.spacedBy(if (tv) 28.dp else 16.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(if (tv) 24.dp else 20.dp)) {
        profiles.forEach { p ->
            val current = p.id == state.list.current
            ProfileTile(p.name, p.color, avatar, current = current && !managing, editing = managing,
                caption = when {
                    state.switchingTo == p.id -> "Switching…"
                    current && !managing -> "Watching now"
                    else -> null
                },
                enabled = !state.busy,
                modifier = (if (p.id == firstId) Modifier.focusRequester(first) else Modifier).testTag("profile-${p.name}")) {
                if (managing) c.edit(p) else c.choose(p.id, beforeSwitch, onChosen)
            }
        }
        if (state.canAdd && profiles.isNotEmpty()) AddTile(avatar, enabled = !state.busy, modifier = Modifier.testTag("profile-add")) { c.add() }
    }
    if (profiles.isEmpty()) {
        CinemaText("Loading profiles…", muted = true, style = CinemaStyle.BodyM)
    }
    state.message?.let {
        Spacer(Modifier.height(20.dp))
        InlineBanner(it.text, Modifier.widthIn(max = 560.dp).testTag("profiles-message"), tone = when (it.tone) {
            AccountMessage.Tone.Success -> FeedbackTone.Success
            AccountMessage.Tone.Info -> FeedbackTone.Info
            AccountMessage.Tone.Error -> FeedbackTone.Error
        })
    }
    Spacer(Modifier.height(if (tv) 18.dp else 32.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (managing) CinemaButton("Done", { c.doneManaging() }, variant = ButtonVariant.Primary, enabled = !state.busy)
        else if (profiles.isNotEmpty()) CinemaButton("Manage profiles", { c.manage() }, icon = Icons.Default.Edit,
            variant = ButtonVariant.Secondary, enabled = !state.busy)
    }
}

@Composable private fun ProfileTile(name: String, color: Int, avatar: Dp, current: Boolean, editing: Boolean, caption: String?,
    enabled: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val tv = LocalTelevision.current
    val control = rememberControlState()
    val focused = control.focused && tv
    Column(modifier.width(avatar + 28.dp)
        .semantics { contentDescription = name; if (current) stateDescription = "Watching now"; if (editing) stateDescription = "Edit" }
        .cinemaControl(control, CinemaShapes.L, if (focused) CinemaColors.FocusFill else Color.Transparent, null, enabled,
            Role.Button, null, onClick, focusScale = 1.06f)
        .padding(vertical = 14.dp, horizontal = 14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(contentAlignment = Alignment.Center) {
            ProfileAvatar(name, color, avatar, Modifier.then(if (current) Modifier.border(3.dp, CinemaColors.TextPrimary, CinemaShapes.Circle) else Modifier))
            // Managing: a pencil badge on the avatar's edge says OK opens the editor.
            if (editing) Box(Modifier.align(Alignment.BottomEnd).size(avatar * .34f).clip(CinemaShapes.Circle)
                .background(CinemaColors.Surface3).border(2.dp, CinemaColors.Canvas, CinemaShapes.Circle), contentAlignment = Alignment.Center) {
                Icon(Icons.Default.Edit, null, Modifier.size(avatar * .18f), tint = CinemaColors.TextPrimary)
            }
        }
        Spacer(Modifier.height(10.dp))
        CinemaText(name, style = CinemaStyle.TitleS, maxLines = 1, textAlign = TextAlign.Center,
            color = if (focused) CinemaColors.OnLight else CinemaColors.TextPrimary, semanticHeading = false)
        CinemaText(caption ?: " ", style = CinemaStyle.Caption, maxLines = 1, textAlign = TextAlign.Center,
            color = if (focused) CinemaColors.OnLight.copy(alpha = .7f) else CinemaColors.TextTertiary)
    }
}

@Composable private fun AddTile(avatar: Dp, enabled: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val tv = LocalTelevision.current
    val control = rememberControlState()
    val focused = control.focused && tv
    Column(modifier.width(avatar + 28.dp).semantics { contentDescription = "Add profile" }
        .cinemaControl(control, CinemaShapes.L, if (focused) CinemaColors.FocusFill else Color.Transparent, null, enabled,
            Role.Button, null, onClick, focusScale = 1.06f)
        .padding(vertical = 14.dp, horizontal = 14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(avatar).clip(CinemaShapes.Circle).background(CinemaColors.Surface2)
            .border(2.dp, CinemaColors.OutlineStrong, CinemaShapes.Circle), contentAlignment = Alignment.Center) {
            Icon(Icons.Default.Add, null, Modifier.size(avatar * .4f), tint = CinemaColors.TextSecondary)
        }
        Spacer(Modifier.height(10.dp))
        CinemaText("Add profile", style = CinemaStyle.TitleS, maxLines = 1, textAlign = TextAlign.Center,
            color = if (focused) CinemaColors.OnLight else CinemaColors.TextSecondary)
        CinemaText(" ", style = CinemaStyle.Caption, maxLines = 1)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun Editor(c: ProfilesController, state: ProfilesUiState, profile: KleerProfile?) {
    val tv = LocalTelevision.current
    var name by remember { mutableStateOf(profile?.name.orEmpty()) }
    // A new profile gets the first colour nobody uses yet.
    var color by remember { mutableIntStateOf(profile?.color
        ?: ProfileColors.indices.firstOrNull { i -> state.list.profiles.none { it.color == i } } ?: 0) }
    val nameFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (tv) { withFrameNanos { }; runCatching { nameFocus.requestFocus() } } }
    val pane = Modifier.widthIn(max = 520.dp).fillMaxWidth()
    Spacer(Modifier.height(if (tv) 16.dp else 12.dp))
    Row(pane, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        CinemaButton("Back", { c.back() }, variant = ButtonVariant.Glass, size = ButtonSize.Compact,
            icon = Icons.AutoMirrored.Filled.ArrowBack, enabled = !state.busy)
        CinemaText(if (profile == null) "Add profile" else "Edit profile", heading = true, style = CinemaStyle.Headline)
    }
    Spacer(Modifier.height(20.dp))
    Column(pane.clip(CinemaShapes.L).background(CinemaColors.Surface1).border(1.dp, CinemaColors.Outline, CinemaShapes.L).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            ProfileAvatar(name.ifBlank { "?" }, color, if (tv) 72.dp else 64.dp)
            Column(Modifier.weight(1f)) {
                CinemaText(name.ifBlank { "New profile" }, style = CinemaStyle.TitleM, maxLines = 1)
                CinemaText(if (profile?.main == true) "Main profile" else "Own Continue watching, Library and Watched marks",
                    muted = true, style = CinemaStyle.BodyS)
            }
        }
        TvSafeTextField(name, { name = it.take(ProfilesController.NAME_LIMIT + 4) }, "Name", fieldModifier = Modifier.testTag("profile-name"),
            focusRequester = nameFocus, placeholder = "Name", enabled = !state.busy, imeAction = ImeAction.Done, input = FieldInput.Name,
            onImeAction = { c.save(name, color) })
        CinemaText("Colour", style = CinemaStyle.LabelL, color = CinemaColors.TextSecondary)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            ProfileColors.forEachIndexed { i, swatch ->
                val control = rememberControlState()
                Box(Modifier.size(if (tv) 44.dp else 48.dp).semantics { contentDescription = ColorNames[i] }
                    .cinemaControl(control, CinemaShapes.Circle, swatch, if (control.focused && tv) CinemaColors.FocusFill else null,
                        !state.busy, Role.RadioButton, i == color, { color = i }, focusScale = 1.15f)
                    .then(if (control.focused && tv) Modifier.border(3.dp, CinemaColors.FocusFill, CinemaShapes.Circle) else Modifier),
                    contentAlignment = Alignment.Center) {
                    if (i == color) Icon(Icons.Default.Check, null, Modifier.size(24.dp), tint = CinemaColors.OnLight)
                }
            }
        }
        CinemaButton(if (state.busy) "Saving…" else "Save", { c.save(name, color) }, Modifier.fillMaxWidth().testTag("profile-save"),
            variant = ButtonVariant.Primary, enabled = !state.busy && name.isNotBlank())
        if (profile != null && !profile.main) {
            if (profile.id == state.list.current) {
                CinemaText("This device is watching as ${profile.name}. Switch to another profile to delete this one.",
                    muted = true, style = CinemaStyle.BodyS)
            } else {
                var confirming by remember { mutableStateOf(false) }
                if (!confirming) CinemaButton("Delete profile", { confirming = true }, Modifier.fillMaxWidth(), variant = ButtonVariant.Danger,
                    enabled = !state.busy)
                else Column(Modifier.fillMaxWidth().clip(CinemaShapes.M).background(CinemaColors.Surface3)
                    .border(1.dp, CinemaColors.Error.copy(alpha = .35f), CinemaShapes.M).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    CinemaText("Delete ${profile.name}?", style = CinemaStyle.TitleS, semanticHeading = true)
                    CinemaText("Their Continue watching, Library and Watched marks are deleted on every device. This can't be undone.",
                        muted = true, style = CinemaStyle.BodyM)
                    val keep = remember { FocusRequester() }
                    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { keep.requestFocus() } }
                    CinemaButton("Keep profile", { confirming = false }, Modifier.focusRequester(keep).fillMaxWidth())
                    CinemaButton("Delete", { confirming = false; c.remove(profile) }, Modifier.fillMaxWidth(), variant = ButtonVariant.Danger,
                        enabled = !state.busy)
                }
            }
        } else if (profile?.main == true) {
            CinemaText("The main profile can be renamed but not deleted. It holds what this account watched before profiles.",
                muted = true, style = CinemaStyle.BodyS)
        }
        state.message?.let {
            InlineBanner(it.text, Modifier.testTag("profiles-message"), tone = if (it.tone == AccountMessage.Tone.Error) FeedbackTone.Error else FeedbackTone.Success)
        }
    }
}

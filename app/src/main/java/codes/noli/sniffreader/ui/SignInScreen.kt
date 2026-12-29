package codes.noli.sniffreader.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldDecorator
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import codes.noli.sniffreader.data.account.isUnprotected

/** Pagehound authenticates once for both books and recordings. */
@Composable
fun SignInScreen(state: SignInState, onConnect: (server: String, username: String, password: String) -> Unit, onBack: (() -> Unit)? = null, step: String? = null) =
    ServerForm("Sign in to Pagehound", state, onConnect, onBack, step)

/** A title, and one column under it. Without an arrow, a narrow screen begins at its margin, so that a long title has room. */
@Composable
internal fun FormPage(title: String, step: String?, onBack: (() -> Unit)?, content: @Composable ColumnScope.() -> Unit) = BoxWithConstraints(Modifier.fillMaxSize()) {
    val narrow = maxWidth < 600.dp
    val edge = if (narrow) Dim.margin else 32.dp
    val start = if (narrow) Dim.margin else 68.dp
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = if (onBack == null) start else 8.dp, end = edge, top = 12.dp, bottom = 8.dp).heightIn(min = Dim.touch), verticalAlignment = Alignment.CenterVertically) {
            if (onBack != null) GlyphButton(Glyph.BACK, "Back", onBack)
            Label(title, Type.screen, Modifier.weight(1f).padding(start = if (onBack == null) 0.dp else 4.dp), lines = 3)
            if (step != null) Label(step, Type.quiet, Modifier.padding(start = 12.dp))
        }
        Column(Modifier.padding(start = start, end = edge).widthIn(max = 640.dp).fillMaxWidth(), content = content)
    }
}

@Composable
private fun ServerForm(title: String, state: SignInState, onConnect: (server: String, username: String, password: String) -> Unit, onBack: (() -> Unit)?, step: String?) {
    val server = rememberTextFieldState(state.server)
    val username = rememberTextFieldState(state.username)
    val password = remember { TextFieldState() } // Never written to saved state.
    val busy = state.stage != SignInStage.IDLE
    val focus = LocalFocusManager.current
    val ready = !busy && !isUnprotected(server.text.toString()) && server.text.isNotBlank() && username.text.isNotBlank() && password.text.isNotEmpty()
    val connect = {
        if (ready) {
            focus.clearFocus()
            onConnect(server.text.toString(), username.text.toString(), password.text.toString())
        }
    }
    FormPage(title, step, onBack.takeIf { !busy || it == null }) {
        // Tight enough that Connect stays above the keyboard.
        Field("Server address", server, enabled = !busy, KeyboardType.Uri)
        if (isUnprotected(server.text.toString())) Label("Use the HTTPS address for your Pagehound server.", Type.strong, Modifier.padding(bottom = 14.dp))
        Field("Username", username, enabled = !busy, fill = ContentType.Username)
        Field("Password", password, enabled = !busy, KeyboardType.Password, ContentType.Password, connect)
        SrButton(if (busy) "Signing in" else "Sign in", connect, Modifier.fillMaxWidth().padding(top = 8.dp), primary = true, enabled = ready)
        val message = if (busy) "Checking your account" else state.error
        if (message != null) Label(message, if (busy) Type.quiet else Type.strong, Modifier.padding(top = 16.dp))
    }
}

/** [fill] lets a password manager offer the right entry. */
@Composable
internal fun Field(label: String, text: TextFieldState, enabled: Boolean, type: KeyboardType = KeyboardType.Text, fill: ContentType? = null, onGo: (() -> Unit)? = null) {
    // With large text the fields move together, or the buttons below wouldn't fit any more.
    val modifier = Modifier.fillMaxWidth().padding(bottom = if (LocalDensity.current.fontScale > 1.3f) 8.dp else 18.dp).semantics { contentDescription = label; fill?.let { contentType = it } }
    val style = Type.body.copy(fontSize = 21.sp)
    // The default cursor blinks, which on e-ink is a refresh every half second.
    val cursor = SolidColor(Color.Transparent)
    val keyboard = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = type, imeAction = if (onGo == null) ImeAction.Next else ImeAction.Go)
    val action = onGo?.let { go -> KeyboardActionHandler { go() } }
    // With no blinking cursor, a heavier frame shows where the typing goes.
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val box = TextFieldDecorator { inner ->
        Box(Modifier.fillMaxWidth().heightIn(min = Dim.touch).border(if (focused) 5.dp else Dim.stroke, Ink.Black).padding(horizontal = 14.dp), Alignment.CenterStart) { inner() }
    }
    Label(label, Type.strong, Modifier.padding(bottom = 4.dp))
    if (type == KeyboardType.Password) {
        // Hidden, not "show the last letter briefly", which would redraw twice per key.
        BasicSecureTextField(text, modifier, enabled = enabled, keyboardOptions = keyboard, onKeyboardAction = action, textStyle = style,
            cursorBrush = cursor, interactionSource = interaction, decorator = box, textObfuscationMode = TextObfuscationMode.Hidden)
    } else {
        BasicTextField(text, modifier, enabled = enabled, textStyle = style, keyboardOptions = keyboard, onKeyboardAction = action,
            lineLimits = TextFieldLineLimits.SingleLine, cursorBrush = cursor, interactionSource = interaction, decorator = box)
    }
}

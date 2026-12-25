package com.purebrowser.ui.shell

import com.purebrowser.ui.components.browserFocusRing
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.input.InputMode
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.purebrowser.R
import com.purebrowser.core.UrlUtils
import com.purebrowser.text.LocalHtmlDocument
import com.purebrowser.ui.theme.BrowserColors

/** The address is a button while browsing and a real, selectable field while editing. */
@Composable
fun Omnibar(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    onFocusChange: (Boolean) -> Unit,
    onNavigate: (String) -> Unit,
    onClear: () -> Unit,
    onRefresh: () -> Unit,
    isFocused: Boolean,
    isLoading: Boolean,
    modifier: Modifier = Modifier,
    certificateError: Boolean = false,
    currentUrl: String? = null,
    onSecurityClick: () -> Unit = {},
    hasCertificate: () -> Boolean = { false },
    onOpenSiteSettings: (() -> Unit)? = null,
    isHomePage: Boolean = false,
    pageTitle: String = "",
    isIncognito: Boolean = false,
    bottomAddressBar: Boolean = false,
    onScanQr: (() -> Unit)? = null,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val requester = remember { FocusRequester() }
    val interactions = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val colors = MaterialTheme.colorScheme
    val shape = CircleShape
    val keyboardFocus = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    val fill by animateColorAsState(if (isFocused && !keyboardFocus) colors.surfaceContainerLow else BrowserColors.address,
        BrowserMotion.chromeFade(), label = "addressFill")
    val hint = stringResource(R.string.omnibar_hint)
    val fieldLabel = stringResource(R.string.ui_address_field)
    val editLabel = if (isHomePage) hint else stringResource(R.string.ui_edit_address)
    LaunchedEffect(isFocused) {
        if (isFocused) { requester.requestFocus(); keyboard?.show() }
    }
    fun submit() {
        if (value.text.isNotBlank()) onNavigate(value.text)
        onFocusChange(false)
        keyboard?.hide()
    }
    val visualInset = if (bottomAddressBar && !isFocused) 2.dp else 0.dp
    // Inset only the painted surface. Layout and hit testing retain the full 48dp row.
    val surface = if (visualInset > 0.dp) Modifier.drawWithCache {
        val inset = visualInset.toPx()
        val radius = (size.height - 2 * inset) / 2
        val outline = Path().apply {
            addRoundRect(RoundRect(Rect(0f, inset, size.width, size.height - inset), CornerRadius(radius)))
        }
        onDrawWithContent { clipPath(outline) { drawRect(fill); this@onDrawWithContent.drawContent() } }
    } else Modifier.clip(shape).drawBehind { drawRect(fill) }
    Row(modifier.fillMaxWidth().heightIn(min = 48.dp).browserFocusRing(shape, verticalInset = visualInset, interactionSource = interactions).then(surface)
        .then(if (isFocused && !keyboardFocus) Modifier.border(1.5.dp, colors.primary, shape) else Modifier),
        verticalAlignment = Alignment.CenterVertically) {
        if (isIncognito && !isFocused && isHomePage) Icon(painterResource(R.drawable.ic_ui_incognito),
            stringResource(R.string.incognito_badge), Modifier.padding(start = 12.dp).size(22.dp))
        if (!isFocused && !isHomePage) {
            if (bottomAddressBar) SecurityIndicator(currentUrl, onSecurityClick,
                certificateError = certificateError, isIncognito = isIncognito, interactive = false)
            else SiteInformationAnchor(currentUrl, hasCertificate, onSecurityClick, onOpenSiteSettings) { open ->
                SecurityIndicator(currentUrl, open, certificateError = certificateError, isIncognito = isIncognito)
            }
        }
        if (isFocused) {
            BasicTextField(value, onValueChange, modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                .focusRequester(requester).semantics { contentDescription = fieldLabel },
                interactionSource = interactions, singleLine = true, textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { submit() }),
                decorationBox = { input -> Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 10.dp), contentAlignment = Alignment.CenterStart) {
                    if (value.text.isEmpty()) Text(hint, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    input()
                } })
            if (value.text.isNotEmpty()) ChromeButton(R.drawable.ic_ui_close, stringResource(R.string.cd_clear), {
                onClear(); requester.requestFocus(); keyboard?.show()
            }, iconSize = 22.dp, insetFocus = true)
            ChromeButton(R.drawable.ic_ui_forward,
                stringResource(if (UrlUtils.isNavigableInput(value.text)) R.string.omnibar_visit else R.string.omnibar_search),
                ::submit, value.text.isNotBlank(), iconSize = 22.dp, insetFocus = true)
        } else {
            val label = when {
                isHomePage -> hint
                LocalHtmlDocument.isLocalUrl(currentUrl) -> stringResource(R.string.local_html_file) + " · " + LocalHtmlDocument.displayName(currentUrl.orEmpty())
                pageTitle.isNotBlank() -> pageTitle
                else -> addressHost(currentUrl.orEmpty()).ifBlank { currentUrl.orEmpty().ifBlank { hint } }
            }
            Box(Modifier.weight(1f).heightIn(min = 48.dp).clickable(interactionSource = interactions, indication = ripple(),
                    onClickLabel = editLabel, role = Role.Button) { onFocusChange(true) }
                .semantics { contentDescription = label }
                .padding(start = 12.dp, end = if (bottomAddressBar) 4.dp else 12.dp, top = 10.dp, bottom = 10.dp), contentAlignment = Alignment.CenterStart) {
                Text(label, style = MaterialTheme.typography.bodyMedium, color = colors.onSurface,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (isHomePage && onScanQr != null) ChromeButton(R.drawable.ic_ui_qr, stringResource(R.string.qr_scan), onScanQr,
                iconSize = 22.dp, insetFocus = true, focusVerticalInset = visualInset)
            if (!isHomePage) ChromeButton(if (isLoading) R.drawable.ic_ui_close else R.drawable.ic_ui_refresh,
                stringResource(if (isLoading) R.string.cd_stop else R.string.cd_reload), onRefresh,
                iconSize = 22.dp, insetFocus = true, focusVerticalInset = visualInset)
        }
    }
}

package com.purebrowser.ui.shell

import com.purebrowser.ui.components.browserFocusRing
import androidx.compose.ui.semantics.Role

import com.purebrowser.ui.components.BrowserPrimaryButton
import com.purebrowser.ui.components.BrowserTextButton
import androidx.compose.ui.res.stringResource
import com.purebrowser.R
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import com.purebrowser.ui.theme.BrowserColors
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.purebrowser.security.SecurityChecker
import com.purebrowser.security.CertificateDetails
import com.purebrowser.security.SecurityLevel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun SecurityIndicator(
    url: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    certificateError: Boolean = false,
    isIncognito: Boolean = false,
    interactive: Boolean = true,
) {
    val textResources = localizedResources()
    val isNativeHomepage = url == "about:blank"
    val localFile = com.purebrowser.text.LocalHtmlDocument.isLocalUrl(url)
    val securityLevel = SecurityChecker.getSecurityLevel(url, certificateError)
    val securityLabel = when {
        localFile -> textResources.getString(R.string.local_html_file)
        isNativeHomepage -> textResources.getString(R.string.ui_shortcuts_homepage)
        securityLevel == SecurityLevel.SECURE -> textResources.getString(R.string.ui_secure_connection)
        securityLevel == SecurityLevel.INSECURE -> textResources.getString(R.string.ui_insecure_connection)
        securityLevel == SecurityLevel.WARNING -> textResources.getString(R.string.ui_connection_warning)
        else -> textResources.getString(R.string.ui_dangerous_connection)
    }
    val warning = !localFile && !isNativeHomepage && securityLevel != SecurityLevel.SECURE
    if (!interactive && !isIncognito && !warning) return

    val incognitoLabel = stringResource(R.string.incognito_badge)
    Box(
        modifier = modifier
            .then(if (interactive) Modifier.size(48.dp) else Modifier.padding(start = 12.dp).size(22.dp))
            .browserFocusRing(CircleShape, interactive && !isNativeHomepage, inset = true)
            .then(if (interactive) Modifier.clip(CircleShape) else Modifier)
            .semantics(mergeDescendants = true) {
                contentDescription = if (isIncognito) incognitoLabel else securityLabel
                if (isIncognito) stateDescription = securityLabel
            }
            .then(if (interactive && !isNativeHomepage) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier),
        contentAlignment = Alignment.Center
    ) {
        // Deliberately not animated. Every other glyph in the app replaces itself across a
        // transition, but this one describes the page currently loaded: fading a lock out over an
        // insecure page would show the previous page's security for as long as the fade lasted, and
        // a security indicator must never be one frame behind what it is reporting.
        Icon(
            // about:blank is the backing document for Pure's native navigation home,
            // not a failed or dangerous network connection.
            painter = painterResource(
                when {
                    isIncognito -> R.drawable.ic_ui_incognito
                    localFile -> R.drawable.ic_ui_file
                    isNativeHomepage -> R.drawable.ic_ui_home
                    securityLevel == SecurityLevel.SECURE -> R.drawable.ic_ui_info
                    securityLevel == SecurityLevel.WARNING || securityLevel == SecurityLevel.INSECURE -> R.drawable.ic_ui_warning
                    else -> R.drawable.ic_ui_warning
                },
            ),
            // The container's merged semantics carries contentDescription/stateDescription once.
            contentDescription = null,
            tint = if (isIncognito) MaterialTheme.colorScheme.onSurface else if (localFile) MaterialTheme.colorScheme.onSurfaceVariant else if (isNativeHomepage) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else {
                when (securityLevel) {
                    SecurityLevel.SECURE -> MaterialTheme.colorScheme.onSurfaceVariant
                    // The design system treats plain HTTP as a warning, not as neutral chrome;
                    // the neutral grey made it look less important than mixed content.
                    SecurityLevel.WARNING, SecurityLevel.INSECURE -> BrowserColors.warning
                    SecurityLevel.DANGEROUS -> MaterialTheme.colorScheme.error
                }
            },
            modifier = Modifier.size(22.dp)
        )
        if (isIncognito && warning) Icon(
            painterResource(R.drawable.ic_ui_warning),
            contentDescription = null,
            tint = if (securityLevel == SecurityLevel.DANGEROUS) MaterialTheme.colorScheme.error else BrowserColors.warning,
            modifier = Modifier.align(Alignment.BottomEnd)
                .then(if (interactive) Modifier.padding(end = 5.dp, bottom = 5.dp) else Modifier.offset(x = 4.dp, y = 4.dp))
                .size(12.dp),
        )
    }
}

/** URL, certificate and accepted warnings captured together when site information is opened. */
internal data class SiteInformationSnapshot(
    val url: String,
    val certificate: CertificateDetails?,
    val certificateErrors: List<Int>,
    val certificateError: Boolean,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SecurityInfoDialog(
    url: String?,
    certificate: CertificateDetails?,
    certificateErrors: List<Int> = emptyList(),
    onDismiss: () -> Unit,
    certificateError: Boolean = false,
) {
    val textResources = localizedResources()
    val securityInfo = SecurityChecker.getSecurityInfo(url, certificateError)
    val securityLevel = SecurityChecker.getSecurityLevel(url, certificateError)
    if (com.purebrowser.text.LocalHtmlDocument.isLocalUrl(url)) {
        BrowserAlertDialog(onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.local_html_file)) },
            text = { Text(com.purebrowser.text.LocalHtmlDocument.displayName(url.orEmpty())) },
            confirmButton = {}, dismissButton = { BrowserTextButton(onClick = onDismiss) { Text(stringResource(R.string.ui_close)) } })
        return
    }

    BrowserAlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                painter = painterResource(
                    when (securityLevel) {
                        SecurityLevel.SECURE -> R.drawable.ic_ui_lock
                        SecurityLevel.WARNING, SecurityLevel.INSECURE -> R.drawable.ic_ui_warning
                        SecurityLevel.DANGEROUS -> R.drawable.ic_ui_warning
                    },
                ),
                contentDescription = null,
                tint = when (securityLevel) {
                    SecurityLevel.SECURE -> MaterialTheme.colorScheme.onSurfaceVariant
                    SecurityLevel.WARNING, SecurityLevel.INSECURE -> BrowserColors.warning
                    SecurityLevel.DANGEROUS -> MaterialTheme.colorScheme.error
                },
                modifier = Modifier.size(48.dp)
            )
        },
        title = {
            Text(
                text = when (securityLevel) {
                    SecurityLevel.SECURE -> textResources.getString(R.string.ui_secure_connection)
                    SecurityLevel.WARNING -> textResources.getString(R.string.ui_connection_warning)
                    SecurityLevel.INSECURE -> textResources.getString(R.string.ui_insecure_connection)
                    SecurityLevel.DANGEROUS -> textResources.getString(R.string.ui_dangerous_connection)
                },
                fontWeight = FontWeight.SemiBold
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                InfoRow(textResources.getString(R.string.ui_website), url ?: textResources.getString(R.string.ui_unknown))
                InfoRow(textResources.getString(R.string.ui_protocol), securityInfo.protocol)

                if (certificate != null) {
                    CertificateCard(certificate)
                } else {
                    Surface(
                        color = BrowserColors.recessedWell,
                        shape = MaterialTheme.shapes.small,
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_ui_info),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = if (securityInfo.protocol == "HTTPS") {
                                    textResources.getString(R.string.ui_the_certificate_is_not_available_yet_wait_for)
                                } else {
                                    textResources.getString(R.string.ui_this_page_has_no_tls_certificate)
                                },
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }

                certificateErrors.forEach { error ->
                    val reason = when (error) {
                        android.net.http.SslError.SSL_EXPIRED -> R.string.ui_the_website_certificate_has_expired
                        android.net.http.SslError.SSL_UNTRUSTED -> R.string.ui_the_website_certificate_is_not_trusted
                        android.net.http.SslError.SSL_IDMISMATCH -> R.string.certificate_hostname_mismatch
                        android.net.http.SslError.SSL_NOTYETVALID -> R.string.certificate_not_yet_valid
                        android.net.http.SslError.SSL_DATE_INVALID -> R.string.ui_the_certificate_is_outside_its_validity_period
                        else -> R.string.ui_ssl_certificate_verification_failed
                    }
                    Text(stringResource(reason), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                }

                if (securityInfo.hasWarnings && !certificateError) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = BrowserColors.warning,
                        shape = MaterialTheme.shapes.small,
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_ui_warning),
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = securityInfo.warningRes?.let { textResources.getString(it, *securityInfo.warningArgs.toTypedArray()) } ?: textResources.getString(R.string.ui_unknown_warning),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }

                val explanation = when (securityLevel) {
                    SecurityLevel.WARNING -> R.string.ui_this_connection_may_have_security_issues_be_careful
                    SecurityLevel.INSECURE -> R.string.ui_this_connection_is_not_encrypted_do_not_enter
                    else -> null
                }
                explanation?.let {
                    Text(stringResource(it), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            BrowserTextButton(onClick = onDismiss) {
                Text(textResources.getString(R.string.ui_ok))
            }
        },
    )
}

@Composable
private fun InfoRow(label: String, value: String, monospace: Boolean = false) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SelectionContainer {
            Text(
                text = value,
                style = if (monospace) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
                fontFamily = if (monospace) FontFamily.Monospace else null,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

@Composable
private fun CertificateCard(certificate: CertificateDetails) {
    val textResources = localizedResources()
    Surface(
        color = BrowserColors.recessedWell,
        shape = MaterialTheme.shapes.small,
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(textResources.getString(R.string.ui_certificate_details), style = MaterialTheme.typography.titleSmall)
            InfoRow(
                textResources.getString(R.string.ui_subject),
                certificate.subjectCommonName
                    ?: certificate.subjectDistinguishedName
                    ?: textResources.getString(R.string.ui_not_provided),
            )
            certificate.subjectOrganization?.let { InfoRow(textResources.getString(R.string.ui_subject_organization), it) }
            certificate.subjectOrganizationalUnit?.let { InfoRow(textResources.getString(R.string.ui_subject_unit), it) }
            InfoRow(
                textResources.getString(R.string.ui_issuer),
                certificate.issuerCommonName
                    ?: certificate.issuerOrganization
                    ?: certificate.issuerDistinguishedName
                    ?: textResources.getString(R.string.ui_not_provided),
            )
            certificate.issuerOrganization
                ?.takeIf { it != certificate.issuerCommonName }
                ?.let { InfoRow(textResources.getString(R.string.ui_issuer_organization), it) }
            certificate.issuerOrganizationalUnit?.let { InfoRow(textResources.getString(R.string.ui_issuer_unit), it) }
            certificate.validFromMillis?.let { InfoRow(textResources.getString(R.string.ui_valid_from), formatCertificateDate(it)) }
            certificate.validUntilMillis?.let { InfoRow(textResources.getString(R.string.ui_valid_until), formatCertificateDate(it)) }
            certificate.isCurrentlyValid?.let { valid ->
                Text(
                    text = if (valid) textResources.getString(R.string.ui_the_certificate_is_currently_valid) else textResources.getString(R.string.ui_the_certificate_is_outside_its_validity_period),
                    style = MaterialTheme.typography.labelLarge,
                    color = if (valid) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                )
            }
            certificate.sha256Fingerprint?.let { InfoRow(stringResource(R.string.certificate_sha256), it, monospace = true) }
            certificate.publicKeyAlgorithm?.let { InfoRow(stringResource(R.string.certificate_public_key_algorithm), it) }
            certificate.publicKeyPem?.let { InfoRow(stringResource(R.string.certificate_public_key), it, monospace = true) }
        }
    }
}

private fun formatCertificateDate(epochMillis: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.getDefault()).format(Date(epochMillis))

@Composable
fun SSLErrorDialog(
    url: String,
    onProceed: () -> Unit,
    onCancel: () -> Unit
) {
    val textResources = localizedResources()
    BrowserAlertDialog(
        onDismissRequest = onCancel,
        buttonsInColumn = true,
        icon = {
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier.size(48.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painter = painterResource(R.drawable.ic_ui_warning),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
        },
        title = {
            Text(
                text = textResources.getString(R.string.ui_ssl_certificate_verification_failed),
                textAlign = TextAlign.Center,
            )
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.small,
                    color = BrowserColors.recessedWell,
                ) {
                    Text(
                        text = textResources.getString(R.string.ui_website_b7aba5, url),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(12.dp),
                    )
                }

                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.small,
                    color = BrowserColors.recessedWell,
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = textResources.getString(R.string.ui_possible_reasons),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        listOf(
                            R.string.ui_the_website_certificate_has_expired,
                            R.string.ui_the_website_certificate_is_not_trusted,
                            R.string.ui_someone_may_be_trying_to_steal_your_information,
                        ).forEach { reason ->
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.Top,
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_ui_warning),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.padding(top = 1.dp).size(14.dp),
                                )
                                Text(
                                    text = textResources.getString(reason),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }

                Text(
                    text = textResources.getString(R.string.ui_we_recommend_leaving_this_website),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        },
        confirmButton = {
            BrowserPrimaryButton(
                onClick = onCancel,
                shape = CircleShape,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Text(textResources.getString(R.string.ui_go_back_to_safety), textAlign = TextAlign.Center)
            }
        },
        dismissButton = {
            BrowserTextButton(
                onClick = onProceed,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Text(
                    text = textResources.getString(R.string.ui_continue_anyway_unsafe),
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center,
                )
            }
        }
    )
}

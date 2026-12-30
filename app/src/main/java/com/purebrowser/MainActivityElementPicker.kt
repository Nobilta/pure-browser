package com.purebrowser

import android.webkit.WebView
import androidx.lifecycle.lifecycleScope
import com.purebrowser.devtools.PageResult
import com.purebrowser.filter.BlockRules
import com.purebrowser.filter.ElementPicker
import com.purebrowser.filter.FilterSubscriptions
import com.purebrowser.filter.PageHide
import com.purebrowser.ui.shell.ElementPickerState
import kotlinx.coroutines.launch

internal fun MainActivity.addUserRule(rule: String, added: String, then: (Boolean) -> Unit = {}) {
    lifecycleScope.launch {
        when (customFilter.addUserRule(rule)) {
            // The rule is in the list either way, so the element is hidden either way; only the
            // message differs. A rule that was refused never hides anything, so the picker does
            // not leave the user with an element gone and nothing stored to bring it back.
            FilterSubscriptions.RuleChange.ADDED -> {
                toast(if (filter.enabled.value) added else getString(R.string.filter_user_rule_saved_disabled))
                then(true)
            }
            FilterSubscriptions.RuleChange.ALREADY_PRESENT -> {
                toast(getString(if (filter.enabled.value) R.string.filter_user_rule_present else R.string.filter_user_rule_saved_disabled))
                then(true)
            }
            FilterSubscriptions.RuleChange.INVALID -> { toast(getString(R.string.filter_user_rule_invalid)); then(false) }
            FilterSubscriptions.RuleChange.FULL -> { toast(getString(R.string.filter_user_rule_full)); then(false) }
            FilterSubscriptions.RuleChange.TOO_LARGE -> { toast(getString(R.string.filter_user_rule_too_large)); then(false) }
            FilterSubscriptions.RuleChange.SAVE_FAILED -> { toast(getString(R.string.filter_user_rule_failed)); then(false) }
        }
    }
}

/**
 * The rule itself is written for the engine, not for reading: the message names what the user
 * pointed at instead, which is what they can still recognise.
 */
internal fun subjectOf(rule: String): String = rule.removePrefix("||").removeSuffix("^")

/**
 * Hides one image in the document that is open right now, without storing anything.
 *
 * The image keeps its own address, so it is matched by that: the same file served from the same
 * address elsewhere on this page goes away with it, which is usually the same ad in a second
 * slot. The hiding lives in the document and dies with it, so a reload brings the image back —
 * that is the point of this action rather than a limitation, and the message says so.
 */
internal fun MainActivity.hideImageForNow(url: String) {
    val target = selectedWebView ?: return
    // evaluateJavascript runs against whatever document the WebView holds when the script is
    // executed, and that is asynchronous. A navigation started in between would hide the image
    // at this address in the *new* page — a document the user asked nothing about — so the
    // document is captured and re-checked before the script is sent.
    val epoch = permissionEpoch
    val documentUrl = target.url
    if (!isSameDocument(target, epoch, documentUrl)) return
    // The message follows what happened: an address that names no image on the page is said out
    // loud rather than reported as a hide that did not occur.
    PageHide.hideMatchingImage(target, url) { hidden ->
        if (!isSameDocument(target, epoch, documentUrl)) return@hideMatchingImage
        toast(getString(if (hidden > 0) R.string.filter_user_rule_hidden else R.string.filter_user_rule_hidden_none))
    }
}

/**
 * Whether [view] is still showing the document a deferred action was started on.
 *
 * The epoch advances on every navigation, and the URL catches a reload that reuses the same
 * WebView without the epoch having moved. Both halves are needed: one names the document, the
 * other names what it contains.
 */
internal fun MainActivity.isSameDocument(view: WebView, epoch: Long, url: String?): Boolean =
    !isFinishing && !isDestroyed && permissionEpoch == epoch &&
        isCurrentWebView(view) && view.url == url

/** Null for a WebView that was never configured, which is what [ElementPicker.start] refuses. */
internal fun MainActivity.pickerFor(view: WebView): ElementPicker? = pages.pickerFor(view)

/** Starts a pick: the page outlines what a finger is over, and the bar writes the rule. */
internal fun MainActivity.startElementPicker(accent: Int, bottomInset: Int, inspect: Boolean = false) {
    val target = selectedWebView ?: return
    if (elementPicker != null) return
    pickerOwner = target
    inspectPicking = inspect
    val started = pickerFor(target)?.start(
        accent, bottomInset,
        onSelection = { selection ->
            // No selection means the pick ended: either the page refused it or it was stopped
            // from this side, and in both cases the bar has nothing left to say.
            elementPicker = selection?.let {
                ElementPickerState.Chosen(it.selector, it.matchCount, it.canParent, it.canChild)
            }
        },
        onEnd = { reason ->
            // The page can refuse after start() has already answered true — an embedded frame
            // looks like a page until its own script runs. This is the only place the reason is
            // known; without it the bar would vanish with no explanation.
            pickerOwner = null
            inspectPicking = false
            if (reason == ElementPicker.End.REFUSED) toast(getString(R.string.picker_unavailable))
        },
        inspect = inspect,
    )
    if (started != true) {
        inspectPicking = false
        pickerOwner = null
        toast(getString(R.string.picker_unavailable))
        return
    }
    elementPicker = ElementPickerState.Picking
}

internal fun MainActivity.stopElementPicker() {
    pickerOwner?.let { pages.pickerFor(it)?.stop() }
    elementPicker = null
    pickerOwner = null
    inspectPicking = false
}

internal fun MainActivity.inspectPickedElement() {
    val target = pickerOwner ?: return
    val session = pages.devTools.sessionFor(target) ?: return
    lifecycleScope.launch {
        val result = session.dom.picked()
        if (pickerOwner !== target || !inspectPicking || !isCurrentWebView(target)) return@launch
        stopElementPicker()
        if (result is PageResult.Ok) session.inspectedNode = result.value
        else toast(getString(R.string.dev_dom_stale))
    }
}

/**
 * Writes the rule for the chosen element, and takes it off the page at once.
 *
 * The rule is stored first, and the page is told to hide the element separately rather than
 * waiting for the engine's next stylesheet: the bar is gone by the time the element disappears,
 * so what the user sees is the element going away after they asked for it, with nothing left on
 * screen suggesting they have to ask twice.
 */
internal fun MainActivity.blockPickedElement(allSites: Boolean) {
    val chosen = elementPicker as? ElementPickerState.Chosen ?: return
    val target = pickerOwner?.takeIf(::isCurrentWebView) ?: return stopElementPicker()
    // The rule is written asynchronously, and the element it hides belongs to this document.
    // Navigating in between would apply the selector to the page that replaced it.
    val epoch = permissionEpoch
    val documentUrl = target.url
    val rule = BlockRules.elementRule(documentUrl?.let(BlockRules::hostOf), chosen.selector, allSites)
    stopElementPicker()
    if (rule == null) {
        // The engine would drop it without a word, so an element this app will not write a rule
        // for is said out loud instead of being left on screen as though it were blocked.
        toast(getString(R.string.filter_user_rule_invalid))
        return
    }
    // Hiding is tied to the rule being stored, not to the gesture having happened: the picker
    // can report a selector the engine would drop (a page can post whatever it likes to the
    // channel), and hiding that element anyway would show the user an element that went away,
    // with a toast saying no rule was written and an empty list where the rule should be. The
    // same applies to a write that failed — the element must not disappear until the rule that
    // would keep it hidden is actually in the list.
    addUserRule(
        rule,
        getString(
            if (allSites) R.string.filter_user_rule_element_added_all
            else R.string.filter_user_rule_element_added
        ),
        then = { stored ->
            if (stored && BlockRules.isUsableElementSelector(chosen.selector) &&
                isSameDocument(target, epoch, documentUrl)
            ) {
                PageHide.apply(target, chosen.selector)
            }
        },
    )
}

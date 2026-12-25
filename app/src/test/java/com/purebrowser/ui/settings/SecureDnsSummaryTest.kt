package com.purebrowser.ui.settings

import com.purebrowser.R
import com.purebrowser.network.SecureDnsController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SecureDnsSummaryTest {
    private val context = RuntimeEnvironment.getApplication()

    @Test fun secureDnsStateMapsToVisibleFailureOrUnsupportedMessage() {
        assertNull(secureDnsSummaryRes(SecureDnsController.State()))
        assertEquals(R.string.secure_dns_unsupported,
            secureDnsSummaryRes(SecureDnsController.State(error = false, supported = false)))
        assertEquals(R.string.secure_dns_apply_failed, secureDnsSummaryRes(SecureDnsController.State(error = true)))
        assertEquals(R.string.secure_dns_unsupported,
            secureDnsSummaryRes(SecureDnsController.State(error = true, supported = false)))
        val failedMessage = context.getString(secureDnsSummaryRes(SecureDnsController.State(error = true))!!)
        assertEquals(context.getString(R.string.secure_dns_apply_failed), failedMessage)
        val unsupportedMessage = context.getString(secureDnsSummaryRes(SecureDnsController.State(error = false, supported = false))!!)
        assertEquals(context.getString(R.string.secure_dns_unsupported), unsupportedMessage)
    }
}

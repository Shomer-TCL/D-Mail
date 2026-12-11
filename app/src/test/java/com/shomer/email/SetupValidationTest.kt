package com.shomer.email

import android.content.Intent
import android.os.Looper
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import com.shomer.email.input.SoftKeys
import com.shomer.email.mail.ConnectionFailure
import com.shomer.email.mail.MailAccount
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.SetupActivity
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w240dp-h320dp-mdpi", application = TestDMailApp::class)
class SetupValidationTest {
    private val ctx get() = RuntimeEnvironment.getApplication()

    @Test fun locksFormAndSavesOnlyTheExactCheckedDetails() {
        val activity = setup().get()
        val result = CompletableDeferred<Pair<Int, ConnectionFailure>?>()
        var checked: MailAccount? = null
        activity.connectionCheck = { checked = it; result.await() }
        activity.findViewById<Button>(R.id.saveButton).performClick()
        idle()
        assertFalse(activity.findViewById<EditText>(R.id.password).isEnabled)
        assertFalse(activity.findViewById<Spinner>(R.id.providerSpinner).isEnabled)
        assertFalse(activity.findViewById<Button>(R.id.saveButton).isEnabled)
        assertEquals("fixture-secret", checked!!.password)
        assertTrue(AccountStore.list(ctx).isEmpty())
        result.complete(null)
        idle()
        assertEquals(listOf(checked), AccountStore.list(ctx))
    }

    @Test fun programmaticEditWhileLockedRequiresRetesting() {
        val activity = setup().get()
        val gate = CompletableDeferred<Pair<Int, ConnectionFailure>?>()
        activity.connectionCheck = { gate.await() }
        activity.findViewById<Button>(R.id.saveButton).performClick()
        idle()
        val password = activity.findViewById<EditText>(R.id.password)
        password.setText("new-fixture-secret")
        gate.complete(null)
        idle()
        assertTrue(AccountStore.list(ctx).isEmpty())
        assertFalse(activity.isFinishing)
        assertTrue(password.isEnabled)
        assertEquals("new-fixture-secret", password.text.toString())
        assertEquals(ctx.getString(R.string.setup_details_changed), status(activity))
    }

    @Test fun leavingSetupCancelsThePendingCommit() {
        val controller = setup()
        val activity = controller.get()
        val gate = CompletableDeferred<Pair<Int, ConnectionFailure>?>()
        activity.connectionCheck = { gate.await() }
        activity.findViewById<Button>(R.id.saveButton).performClick()
        idle()
        controller.pause()
        gate.complete(null)
        idle()
        assertTrue(AccountStore.list(ctx).isEmpty())
        assertEquals(ctx.getString(R.string.setup_validation_interrupted), status(activity))
        assertTrue(activity.findViewById<Button>(R.id.saveButton).isEnabled)
    }

    @Test fun matchedHostWithCustomPortDoesNotSelectProviderPreset() {
        val custom = MailAccount("custom", "Test", "test@example.test", "fixture-secret",
            "imap.gmail.com", 1993, true, "smtp.gmail.com", 1465, true)
        AccountStore.save(ctx, custom)
        SoftKeys.setMode(ctx, "off")
        val activity = Robolectric.buildActivity(SetupActivity::class.java, Intent(ctx, SetupActivity::class.java)
            .putExtra(SetupActivity.EXTRA_ACCOUNT_ID, custom.id)).setup().get()
        val provider = activity.findViewById<Spinner>(R.id.providerSpinner)
        assertEquals(provider.count - 1, provider.selectedItemPosition)
        assertEquals("1993", activity.findViewById<EditText>(R.id.imapPort).text.toString())
        activity.connectionCheck = { error("Invalid inputs must not attempt a connection") }
        activity.findViewById<EditText>(R.id.smtpPort).setText("65536")
        activity.findViewById<Button>(R.id.saveButton).performClick()
        idle()
        assertEquals(ctx.getString(R.string.setup_invalid_port), status(activity))
        assertEquals(custom, AccountStore.get(ctx, custom.id))
    }

    private fun setup() = Robolectric.buildActivity(SetupActivity::class.java).apply {
        SoftKeys.setMode(ctx, "off")
    }.setup().also { c ->
        c.get().findViewById<Spinner>(R.id.providerSpinner).setSelection(0)
        c.get().findViewById<EditText>(R.id.email).setText("test@example.test")
        c.get().findViewById<EditText>(R.id.password).setText("fixture-secret")
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun status(activity: SetupActivity) = activity.findViewById<TextView>(R.id.setupStatus).text.toString()
}

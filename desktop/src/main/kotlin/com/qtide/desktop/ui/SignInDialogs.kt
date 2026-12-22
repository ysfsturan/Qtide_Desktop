package com.qtide.desktop.ui

import com.qtide.core.model.Service
import com.qtide.core.sources.amazon.AmazonCountry
import com.qtide.core.sources.amazon.AmazonLoginStart
import com.qtide.core.sources.deezer.DeezerLoginStage
import com.qtide.core.sources.tidal.DeviceLogin
import com.qtide.core.sources.tidal.DevicePoll
import com.qtide.desktop.DesktopApp
import com.qtide.desktop.accounts.AppleOutcome
import com.qtide.desktop.accounts.TidalBegin
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dialog
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Window
import java.util.Locale
import javax.swing.BorderFactory
import javax.swing.DefaultListCellRenderer
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.JSeparator
import javax.swing.JTextField
import javax.swing.SwingUtilities
import javax.swing.Timer

/** Opens the per-service sign-in dialogs from the Services tab. */
object SignInDialogs {
    fun open(owner: Window?, app: DesktopApp, service: Service, onDone: () -> Unit) {
        val dialog: JDialog = when (service) {
            Service.DEEZER -> DeezerDialog(owner, app, onDone)
            Service.QOBUZ -> QobuzDialog(owner, app, onDone)
            Service.TIDAL -> TidalDialog(owner, app, onDone)
            Service.APPLE -> AppleDialog(owner, app, onDone)
            Service.AMAZON -> AmazonDialog(owner, app, onDone)
        }
        dialog.isVisible = true
    }
}

/**
 * Shared modal dialog plumbing: a form in the centre, a status line (plus optional detail
 * line) and a Close button at the bottom, and [runAsync] so network / Python calls never run
 * on the Swing event dispatch thread.
 */
internal abstract class BaseSignInDialog(
    owner: Window?,
    title: String,
    protected val app: DesktopApp,
    private val onDone: () -> Unit,
) : JDialog(owner, title, Dialog.ModalityType.APPLICATION_MODAL) {
    protected val statusLabel = JLabel(" ").apply { font = font.deriveFont(Font.PLAIN, 12.5f) }
    protected val detailLabel = JLabel(" ").apply {
        font = font.deriveFont(Font.PLAIN, 11.5f)
        foreground = Theme.color("Qtide.muted")
        isVisible = false
    }
    protected val buttons = ArrayList<JComponent>()
    protected var busy: Boolean = false
        private set
    protected var finished: Boolean = false
        private set

    protected fun status(text: String, color: Color = Theme.color("Qtide.muted")) {
        statusLabel.text = text
        statusLabel.foreground = color
    }

    protected fun detail(text: String?) {
        detailLabel.text = text.orEmpty()
        detailLabel.isVisible = !text.isNullOrBlank()
    }

    protected fun setBusy(value: Boolean, message: String? = null) {
        busy = value
        buttons.forEach { it.isEnabled = !value }
        if (value) detail(null)
        if (message != null) status(message, Theme.color("Qtide.muted"))
        onBusyChanged(value)
    }

    /** Hook for dialogs that re-enable only some buttons after a busy period. */
    protected open fun onBusyChanged(busy: Boolean) {}

    /** Runs [work] on a background thread; [onResult] runs on the EDT unless the dialog closed. */
    protected fun <T> runAsync(work: () -> T, onResult: (Result<T>) -> Unit) {
        Thread {
            val result = runCatching(work)
            SwingUtilities.invokeLater {
                if (!isDisplayable) return@invokeLater
                onResult(result)
            }
        }.apply { isDaemon = true; start() }
    }

    protected fun finish(label: String) {
        finished = true
        status(Strings.t("signin.done", label), Theme.OK)
        onDone()
        dispose()
    }

    protected fun formRow(caption: String, field: JComponent): JPanel = JPanel(BorderLayout(10, 0)).apply {
        isOpaque = false
        val cap = UiKit.label(caption, 12.5f).apply { preferredSize = Dimension(190, preferredSize.height) }
        add(cap, BorderLayout.WEST)
        add(field, BorderLayout.CENTER)
    }

    protected fun buttonRow(vararg components: JComponent): JPanel = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
        isOpaque = false
        components.forEach { add(it) }
    }

    protected fun layoutDialog(form: JComponent) {
        val bottom = JPanel(BorderLayout(0, 6)).apply {
            isOpaque = false
            val texts = JPanel(BorderLayout(0, 2)).apply {
                isOpaque = false
                add(statusLabel, BorderLayout.NORTH)
                add(detailLabel, BorderLayout.CENTER)
            }
            add(texts, BorderLayout.NORTH)
            val row = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 0)).apply {
                isOpaque = false
                add(JButton(Strings.t("common.close")).apply { addActionListener { dispose() } })
            }
            add(row, BorderLayout.SOUTH)
        }
        val root = JPanel(BorderLayout(0, 14)).apply {
            background = Theme.color("Qtide.card")
            border = BorderFactory.createEmptyBorder(18, 20, 14, 20)
            add(form, BorderLayout.CENTER)
            add(bottom, BorderLayout.SOUTH)
        }
        contentPane = root
        pack()
        minimumSize = Dimension(600, minimumSize.height)
        setLocationRelativeTo(owner)
    }
}

/** Deeza: e-mail + password (`DeezerAuth.login`) or the ARL cookie fallback. */
internal class DeezerDialog(owner: Window?, app: DesktopApp, onDone: () -> Unit) :
    BaseSignInDialog(owner, Strings.t("signin.deezer.title"), app, onDone) {
    private val emailField = JTextField(26)
    private val passwordField = JPasswordField(26)
    private val arlField = JTextField(40)
    private val signInBtn = UiKit.accentButton(Strings.t("signin.deezer.submit")) { submitPassword() }
    private val arlBtn = UiKit.button(Strings.t("signin.deezer.arlSubmit")) { submitArl() }

    init {
        buttons += listOf(signInBtn, arlBtn)
        val form = UiKit.stack(
            listOf(
                formRow(Strings.t("signin.deezer.email"), emailField),
                formRow(Strings.t("signin.deezer.password"), passwordField),
                UiKit.paragraph(Strings.t("signin.deezer.hint"), 12f),
                buttonRow(signInBtn),
                JSeparator(),
                UiKit.label(Strings.t("signin.deezer.arlSection"), 13f, true),
                UiKit.paragraph(Strings.t("signin.deezer.arlHint"), 12f),
                formRow(Strings.t("signin.deezer.arlLabel"), arlField),
                buttonRow(arlBtn),
            ),
            10,
        )
        layoutDialog(form)
    }

    private fun submitPassword() {
        val email = emailField.text.trim()
        val password = String(passwordField.password)
        if (email.isEmpty() || password.isEmpty()) {
            status(Strings.t("signin.deezer.credentialsRequired"), Theme.ERROR)
            return
        }
        setBusy(true, Strings.t("signin.deezer.stage", Strings.t("signin.deezer.stage.auth")))
        runAsync({
            app.accounts.signInDeezer(email, password) { stage ->
                val key = when (stage) {
                    DeezerLoginStage.AUTH_PAGE -> "signin.deezer.stage.auth"
                    DeezerLoginStage.PASSWORD_CHECK -> "signin.deezer.stage.password"
                    DeezerLoginStage.ARL_FETCH -> "signin.deezer.stage.arl"
                }
                SwingUtilities.invokeLater {
                    if (isDisplayable && busy) status(Strings.t("signin.deezer.stage", Strings.t(key)))
                }
            }
        }) { result ->
            val outcome = result.getOrNull()
            setBusy(false)
            when {
                outcome == null -> status(result.exceptionOrNull()?.message ?: "Sign-in failed", Theme.ERROR)
                outcome.ok -> finish(outcome.label)
                else -> status(outcome.message, Theme.ERROR)
            }
        }
    }

    private fun submitArl() {
        val arl = arlField.text.trim()
        if (arl.isEmpty()) {
            status(Strings.t("signin.deezer.arlRequired"), Theme.ERROR)
            return
        }
        setBusy(true, Strings.t("common.working"))
        runAsync({ app.accounts.signInDeezerArl(arl) }) { result ->
            val outcome = result.getOrNull()
            setBusy(false)
            when {
                outcome == null -> status(result.exceptionOrNull()?.message ?: "Sign-in failed", Theme.ERROR)
                outcome.ok -> finish(outcome.label)
                else -> status(outcome.message, Theme.ERROR)
            }
        }
    }
}

/** Kobuz: user token (plus optional app id:secret pair) pasted from the web player. */
internal class QobuzDialog(owner: Window?, app: DesktopApp, onDone: () -> Unit) :
    BaseSignInDialog(owner, Strings.t("signin.qobuz.title"), app, onDone) {
    private val tokenField = JPasswordField(36)
    private val pairField = JTextField(36)
    private val saveBtn = UiKit.accentButton(Strings.t("signin.qobuz.submit")) { submit() }

    init {
        buttons += saveBtn
        val form = UiKit.stack(
            listOf(
                UiKit.paragraph(Strings.t("signin.qobuz.tokenHint"), 12.5f, javax.swing.UIManager.getColor("Label.foreground") ?: Color.DARK_GRAY),
                formRow(Strings.t("signin.qobuz.tokenLabel"), tokenField),
                formRow(Strings.t("signin.qobuz.pairLabel"), pairField),
                UiKit.paragraph(Strings.t("signin.qobuz.pairHint"), 12f),
                UiKit.paragraph(Strings.t("signin.qobuz.privacy"), 12f),
                buttonRow(saveBtn),
            ),
            10,
        )
        layoutDialog(form)
    }

    private fun submit() {
        val token = String(tokenField.password).trim()
        if (token.isEmpty()) {
            status(Strings.t("signin.qobuz.tokenRequired"), Theme.ERROR)
            return
        }
        setBusy(true, Strings.t("common.working"))
        runAsync({ app.accounts.signInQobuz(token, pairField.text) }) { result ->
            val outcome = result.getOrNull()
            setBusy(false)
            when {
                outcome == null -> status(result.exceptionOrNull()?.message ?: "Sign-in failed", Theme.ERROR)
                outcome.ok -> finish(outcome.label)
                else -> status(outcome.message, Theme.ERROR)
            }
        }
    }
}

/** Tydal: device-code flow (code + link, polled while the dialog is open) or refresh token paste. */
internal class TidalDialog(owner: Window?, app: DesktopApp, onDone: () -> Unit) :
    BaseSignInDialog(owner, Strings.t("signin.tidal.title"), app, onDone) {
    private val getCodeBtn = UiKit.accentButton(Strings.t("signin.tidal.getCode")) { requestCode() }
    private val openLinkBtn = UiKit.button(Strings.t("signin.tidal.openLink")) { openLink() }
    private val codeValue = UiKit.label("— — —", 30f, true)
    private val waitLabel = UiKit.muted("", 12.5f)
    private val tokenField = JTextField(36)
    private val tokenBtn = UiKit.button(Strings.t("signin.tidal.tokenSubmit")) { submitToken() }
    private var login: DeviceLogin? = null
    private var pollTimer: Timer? = null
    private var polling = false
    private var intervalMs = 5000L
    private var nextPollAt = 0L
    private var deadline = 0L

    init {
        buttons += listOf(getCodeBtn, openLinkBtn, tokenBtn)
        openLinkBtn.isEnabled = false
        val codePanel = JPanel(BorderLayout(0, 6)).apply {
            isOpaque = false
            add(UiKit.muted(Strings.t("signin.tidal.codeLabel"), 12f), BorderLayout.NORTH)
            add(codeValue, BorderLayout.CENTER)
            add(waitLabel, BorderLayout.SOUTH)
        }
        val form = UiKit.stack(
            listOf(
                UiKit.paragraph(Strings.t("signin.tidal.intro"), 12.5f, javax.swing.UIManager.getColor("Label.foreground") ?: Color.DARK_GRAY),
                buttonRow(getCodeBtn, openLinkBtn),
                codePanel,
                JSeparator(),
                UiKit.label(Strings.t("signin.tidal.tokenSection"), 13f, true),
                formRow(Strings.t("signin.tidal.tokenLabel"), tokenField),
                buttonRow(tokenBtn),
            ),
            10,
        )
        layoutDialog(form)
    }

    override fun onBusyChanged(busy: Boolean) {
        if (!busy) {
            openLinkBtn.isEnabled = login != null && pollTimer != null
        }
    }

    override fun dispose() {
        stopPolling()
        super.dispose()
    }

    private fun requestCode() {
        stopPolling()
        login = null
        codeValue.text = "— — —"
        waitLabel.text = ""
        setBusy(true, Strings.t("common.working"))
        runAsync({ app.accounts.tidalBegin(fresh = true) }) { result ->
            val begin = result.getOrNull()
            setBusy(false)
            when (begin) {
                null -> status(result.exceptionOrNull()?.message ?: "Could not get a Tydal code.", Theme.ERROR)
                is TidalBegin.Failed -> status(begin.message, Theme.ERROR)
                is TidalBegin.Ready -> {
                    login = begin.login
                    codeValue.text = begin.login.userCode.chunked(4).joinToString(" ")
                    openLinkBtn.isEnabled = true
                    status(Strings.t("signin.tidal.intro"))
                    startPolling(begin.login)
                }
            }
        }
    }

    private fun openLink() {
        val link = login?.link ?: return
        if (!UiKit.openUrl(link)) {
            UiKit.copyToClipboard(link)
            status(link, Theme.WARN)
        }
    }

    private fun startPolling(deviceLogin: DeviceLogin) {
        stopPolling()
        intervalMs = deviceLogin.interval.coerceAtLeast(1L) * 1000L
        nextPollAt = System.currentTimeMillis() + intervalMs
        deadline = System.currentTimeMillis() + deviceLogin.expiresIn * 1000L
        pollTimer = Timer(500) { tick(deviceLogin) }.apply { start() }
        tick(deviceLogin)
    }

    private fun tick(deviceLogin: DeviceLogin) {
        val now = System.currentTimeMillis()
        if (now > deadline) {
            stopPolling()
            openLinkBtn.isEnabled = false
            status(Strings.t("signin.tidal.expired"), Theme.ERROR)
            return
        }
        waitLabel.text = Strings.t("signin.tidal.waiting", formatRemaining(deadline - now))
        if (now < nextPollAt || polling || busy) return
        polling = true
        nextPollAt = now + intervalMs
        runAsync({ app.accounts.tidalPoll(deviceLogin.deviceCode) }) { result ->
            polling = false
            if (!isDisplayable) return@runAsync
            when (val poll = result.getOrNull() ?: DevicePoll.Pending) {
                DevicePoll.Pending -> Unit
                DevicePoll.SlowDown -> intervalMs += 5000L
                DevicePoll.Expired -> {
                    stopPolling()
                    openLinkBtn.isEnabled = false
                    status(Strings.t("signin.tidal.expired"), Theme.ERROR)
                }
                DevicePoll.Denied -> {
                    stopPolling()
                    openLinkBtn.isEnabled = false
                    app.container.settings.clearTidalPending()
                    status(Strings.t("signin.tidal.denied"), Theme.ERROR)
                }
                is DevicePoll.Ok -> {
                    stopPolling()
                    finishWithToken(poll.refreshToken)
                }
                is DevicePoll.Failed -> {
                    stopPolling()
                    openLinkBtn.isEnabled = false
                    app.container.settings.clearTidalPending()
                    status(Strings.t("services.verifyFailed", poll.reason), Theme.ERROR)
                }
            }
        }
    }

    private fun stopPolling() {
        pollTimer?.stop()
        pollTimer = null
        polling = false
    }

    private fun submitToken() {
        val token = tokenField.text.trim()
        if (token.isEmpty()) {
            status(Strings.t("signin.tidal.tokenRequired"), Theme.ERROR)
            return
        }
        stopPolling()
        finishWithToken(token)
    }

    private fun finishWithToken(token: String) {
        setBusy(true, Strings.t("common.working"))
        runAsync({ app.accounts.tidalFinish(token) }) { result ->
            val outcome = result.getOrNull()
            setBusy(false)
            when {
                outcome == null -> status(result.exceptionOrNull()?.message ?: "Sign-in failed", Theme.ERROR)
                outcome.ok -> finish(outcome.label)
                else -> status(outcome.message, Theme.ERROR)
            }
        }
    }

    private fun formatRemaining(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        return String.format(Locale.US, "%d:%02d", total / 60, total % 60)
    }
}

/** Appel Music: e-mail + password (+ 6-digit 2FA code) through the Hiro Python bridge. */
internal class AppleDialog(owner: Window?, app: DesktopApp, onDone: () -> Unit) :
    BaseSignInDialog(owner, Strings.t("signin.apple.title"), app, onDone) {
    private val emailField = JTextField(26)
    private val passwordField = JPasswordField(26)
    private val codeField = JTextField(10)
    private val codeRow = formRow(Strings.t("signin.apple.codeLabel"), codeField)
    private val submitBtn = UiKit.accentButton(Strings.t("signin.apple.submit")) { submit() }
    private var needsCode = false

    init {
        buttons += submitBtn
        codeRow.isVisible = false
        val form = UiKit.stack(
            listOf(
                formRow(Strings.t("signin.apple.email"), emailField),
                formRow(Strings.t("signin.apple.password"), passwordField),
                codeRow,
                UiKit.paragraph(Strings.t("signin.apple.hint"), 12f),
                buttonRow(submitBtn),
            ),
            10,
        )
        layoutDialog(form)
    }

    private fun showCodeRow() {
        needsCode = true
        codeRow.isVisible = true
        submitBtn.text = Strings.t("signin.apple.verify")
        pack()
    }

    private fun submit() {
        val email = emailField.text.trim()
        val password = String(passwordField.password)
        val code = codeField.text.trim()
        if (email.isEmpty() || password.isEmpty()) {
            status(Strings.t("signin.apple.credentialsRequired"), Theme.ERROR)
            return
        }
        if (needsCode && code.length != 6) {
            status(Strings.t("signin.apple.codeInvalid"), Theme.ERROR)
            return
        }
        setBusy(true, Strings.t(if (needsCode) "signin.apple.verifying" else "signin.apple.working"))
        runAsync({ app.accounts.signInApple(email, password, code) }) { result ->
            val outcome = result.getOrNull()
            setBusy(false)
            when (outcome) {
                null -> status(result.exceptionOrNull()?.message ?: "Sign-in failed", Theme.ERROR)
                is AppleOutcome.Ok -> finish(outcome.label)
                AppleOutcome.NeedsTwoFactor -> {
                    showCodeRow()
                    status(Strings.t("signin.apple.twoFactor"), Theme.WARN)
                    codeField.requestFocusInWindow()
                }
                is AppleOutcome.BadCode -> {
                    showCodeRow()
                    status(outcome.message, Theme.ERROR)
                }
                is AppleOutcome.Failed -> {
                    if (outcome.needsTwoFactor) showCodeRow()
                    status(outcome.message, Theme.ERROR)
                    detail(outcome.detail.takeIf { it.isNotBlank() }?.let { Strings.t("signin.apple.detail", it.take(240)) })
                }
            }
        }
    }
}

/** Amazin Music: OAuth URL in the default browser, then paste the maplanding callback URL. */
internal class AmazonDialog(owner: Window?, app: DesktopApp, onDone: () -> Unit) :
    BaseSignInDialog(owner, Strings.t("signin.amazon.title"), app, onDone) {
    private val countryCombo = JComboBox<AmazonCountry>()
    private val openBtn = UiKit.accentButton(Strings.t("signin.amazon.open")) { startLogin() }
    private val restartBtn = UiKit.button(Strings.t("signin.amazon.restart")) { startLogin() }
    private val callbackField = JTextField(44)
    private val finishBtn = UiKit.button(Strings.t("signin.amazon.finish")) { finishLogin() }
    private val urlField = UiKit.readOnlyField("")
    private val urlRow = JPanel(BorderLayout(10, 0)).apply {
        isOpaque = false
        isVisible = false
    }
    private var start: AmazonLoginStart? = null
    private var countriesLoaded = false

    init {
        buttons += listOf(openBtn, restartBtn, finishBtn)
        openBtn.isEnabled = false
        restartBtn.isEnabled = false
        finishBtn.isEnabled = false
        countryCombo.renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean,
            ): Component {
                val label = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus)
                if (label is JLabel && value is AmazonCountry) {
                    label.text = "${value.name} (${value.code})"
                }
                return label
            }
        }
        urlRow.add(urlField, BorderLayout.CENTER)
        urlRow.add(UiKit.copyButton("URL") { urlField.text }, BorderLayout.EAST)
        val form = UiKit.stack(
            listOf(
                formRow(Strings.t("signin.amazon.country"), countryCombo),
                buttonRow(openBtn, restartBtn),
                urlRow,
                UiKit.paragraph(Strings.t("signin.amazon.openHint"), 12f),
                formRow(Strings.t("signin.amazon.callbackLabel"), callbackField),
                buttonRow(finishBtn),
            ),
            10,
        )
        layoutDialog(form)
        loadCountries()
    }

    override fun dispose() {
        if (!finished) app.accounts.amazonLoginCancel()
        super.dispose()
    }

    private fun loadCountries() {
        setBusy(true, Strings.t("common.working"))
        runAsync({ app.accounts.amazonCountries() }) { result ->
            val list = result.getOrNull().orEmpty()
            setBusy(false)
            if (list.isEmpty()) {
                val reason = result.exceptionOrNull()?.message?.takeIf { it.isNotBlank() }
                status(reason ?: Strings.t("signin.amazon.countriesFailed"), Theme.ERROR)
                openBtn.isEnabled = false
                return@runAsync
            }
            countriesLoaded = true
            countryCombo.removeAllItems()
            list.forEach { countryCombo.addItem(it) }
            val device = Locale.getDefault().country.trim().uppercase()
            val preferred = list.firstOrNull { it.code == device }?.code
                ?: list.firstOrNull { it.code == "US" }?.code
                ?: list.first().code
            countryCombo.selectedItem = list.first { it.code == preferred }
            openBtn.isEnabled = true
            status("")
        }
    }

    private fun startLogin() {
        val country = countryCombo.selectedItem as? AmazonCountry ?: return
        setBusy(true, Strings.t("signin.amazon.starting"))
        runAsync({ app.accounts.amazonLoginStart(country.code) }) { result ->
            val started = result.getOrNull()
            setBusy(false)
            if (started == null) {
                status(result.exceptionOrNull()?.message ?: "Could not start Amazin Music sign-in.", Theme.ERROR)
                openBtn.isEnabled = countriesLoaded
                return@runAsync
            }
            start = started
            urlField.text = started.url
            urlRow.isVisible = true
            openBtn.isEnabled = false
            restartBtn.isEnabled = true
            finishBtn.isEnabled = true
            pack()
            status(Strings.t("signin.amazon.openHint"))
            if (!UiKit.openUrl(started.url)) {
                status(Strings.t("signin.amazon.browserFailed", started.url), Theme.WARN)
            }
        }
    }

    private fun finishLogin() {
        val url = callbackField.text.trim()
        if (url.isEmpty()) {
            status(Strings.t("signin.amazon.callbackRequired"), Theme.ERROR)
            return
        }
        setBusy(true, Strings.t("signin.amazon.finishing"))
        runAsync({ app.accounts.amazonLoginFinish(url) }) { result ->
            val outcome = result.getOrNull()
            setBusy(false)
            when {
                outcome == null -> status(result.exceptionOrNull()?.message ?: "Sign-in failed", Theme.ERROR)
                outcome.ok -> finish(outcome.label)
                else -> {
                    status(outcome.message, Theme.ERROR)
                    restartBtn.isEnabled = start != null
                    finishBtn.isEnabled = start != null
                }
            }
        }
    }
}

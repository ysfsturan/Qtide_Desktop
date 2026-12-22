package com.qtide.desktop.ui

import com.qtide.core.model.Service
import com.qtide.desktop.DesktopApp
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.border.LineBorder

/** Services tab: one card per service with sign-in / verify / sign-out actions. */
class ServicesPanel(private val app: DesktopApp) : JPanel(BorderLayout()), Refreshable {
    private val subtitle = UiKit.subtitle("")
    private val cards = LinkedHashMap<Service, ServiceCard>()

    init {
        val header = JPanel(BorderLayout(0, 4)).apply {
            isOpaque = false
            add(UiKit.title(Strings.t("services.title")), BorderLayout.NORTH)
            add(subtitle, BorderLayout.CENTER)
        }
        val items = ArrayList<JComponent>()
        items += header
        for (service in Service.entries) {
            val card = ServiceCard(service)
            cards[service] = card
            items += card
        }
        add(UiKit.page(UiKit.stack(items, 12)), BorderLayout.CENTER)
    }

    override fun refresh() {
        val connected = app.accounts.connectedServices().toSet()
        subtitle.text = Strings.t("services.subtitle", connected.size, Service.entries.size)
        for ((service, card) in cards) card.refresh(service in connected)
    }

    private inner class ServiceCard(private val service: Service) : UiKit.CardPanel() {
        private val dot = StatusDot(12)
        private val nameLabel = UiKit.label(service.brandName, 16f, true)
        private val descLabel = UiKit.muted(Strings.serviceDescription(service), 12.5f)
        private val statusLabel = UiKit.label("", 12.5f, true)
        private val detailLabel = UiKit.muted("", 12f)
        private val signInBtn = UiKit.accentButton(Strings.t("common.signIn")) { openSignIn() }
        private val verifyBtn = UiKit.button(Strings.t("common.verify")) { verify() }
        private val signOutBtn = UiKit.button(Strings.t("common.signOut")) { signOut() }

        @Volatile
        private var flashUntil: Long = 0L

        init {
            background = Theme.color("Qtide.card")
            border = BorderFactory.createCompoundBorder(
                LineBorder(Theme.color("Qtide.border"), 1, true),
                BorderFactory.createEmptyBorder(14, 16, 14, 16),
            )
            val texts = JPanel(BorderLayout(0, 4)).apply {
                isOpaque = false
                add(nameLabel, BorderLayout.NORTH)
                add(descLabel, BorderLayout.CENTER)
                val statusRow = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
                    isOpaque = false
                    add(dot)
                    add(statusLabel)
                    add(detailLabel)
                }
                add(statusRow, BorderLayout.SOUTH)
            }
            val buttons = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply {
                isOpaque = false
                add(signInBtn)
                add(verifyBtn)
                add(signOutBtn)
            }
            add(texts, BorderLayout.CENTER)
            add(buttons, BorderLayout.EAST)
        }

        fun refresh(connected: Boolean) {
            if (app.demo) {
                dot.color = Theme.OK
                statusLabel.text = Strings.t("services.demo")
                statusLabel.foreground = Theme.OK
                detailLabel.text = service.brandName
                signInBtn.isEnabled = false
                verifyBtn.isEnabled = false
                signOutBtn.isEnabled = false
                return
            }
            signInBtn.isEnabled = !connected
            verifyBtn.isEnabled = connected
            signOutBtn.isEnabled = connected
            if (System.currentTimeMillis() < flashUntil) return
            if (connected) {
                dot.color = Theme.OK
                statusLabel.text = Strings.t("services.signedIn")
                statusLabel.foreground = Theme.OK
                detailLabel.text = app.accounts.label(service) ?: service.displayName
            } else {
                dot.color = if (Theme.dark) java.awt.Color(0x6B7078) else java.awt.Color(0xB4BAC2)
                statusLabel.text = Strings.t("services.notSignedIn")
                statusLabel.foreground = Theme.color("Qtide.muted")
                detailLabel.text = ""
            }
        }

        private fun flash(text: String, color: java.awt.Color, millis: Long = 6000L) {
            flashUntil = System.currentTimeMillis() + millis
            statusLabel.text = text
            statusLabel.foreground = color
        }

        private fun openSignIn() {
            SignInDialogs.open(SwingUtilities.getWindowAncestor(this), app, service) {
                flashUntil = 0L
                refresh()
            }
        }

        private fun verify() {
            flash(Strings.t("common.working"), Theme.color("Qtide.muted"), 30_000L)
            verifyBtn.isEnabled = false
            Thread {
                val outcome = app.accounts.verify(service)
                SwingUtilities.invokeLater {
                    if (!isDisplayable) return@invokeLater
                    if (outcome.ok) {
                        flash(Strings.t("services.verifyOk", outcome.label), Theme.OK)
                    } else {
                        flash(Strings.t("services.verifyFailed", outcome.message), Theme.ERROR)
                    }
                    verifyBtn.isEnabled = app.accounts.isConnected(service)
                }
            }.apply { isDaemon = true; start() }
        }

        private fun signOut() {
            val name = service.brandName
            if (!UiKit.confirm(this, Strings.t("services.signOutTitle"), Strings.t("services.signOutText", name), Strings.t("services.signOutAction"))) {
                return
            }
            flash(Strings.t("common.working"), Theme.color("Qtide.muted"), 30_000L)
            Thread {
                app.accounts.signOut(service)
                SwingUtilities.invokeLater {
                    if (!isDisplayable) return@invokeLater
                    flashUntil = 0L
                    refresh()
                }
            }.apply { isDaemon = true; start() }
        }
    }
}

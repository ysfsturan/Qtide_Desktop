package com.qtide.desktop.ui

/** A panel that can re-read application state when it becomes visible or on the UI tick. */
interface Refreshable {
    fun refresh()
}

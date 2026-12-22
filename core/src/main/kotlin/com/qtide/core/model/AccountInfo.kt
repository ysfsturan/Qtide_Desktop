package com.qtide.core.model

import com.qtide.core.util.AccountLabel

/** Non-secret account identity returned by [ServiceBackend.verify]. */
data class AccountInfo(
    /** Display name, or a masked e-mail when the service exposes no name. */
    val displayName: String? = null,
    val plan: String? = null,
    val country: String? = null,
    val qualitySummary: String? = null,
) {
    /** One-line label including the service prefix: `Qtide Deezer · Name · Plan · DE`. */
    fun labelFor(service: Service): String = AccountLabel.forAccount(service, this)
}

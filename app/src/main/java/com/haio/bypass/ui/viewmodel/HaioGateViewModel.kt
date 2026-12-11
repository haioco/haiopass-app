package com.haio.bypass.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.haio.bypass.HaioPrefs
import com.haio.bypass.config.TrojanUrlParser
import com.haio.bypass.network.haiocloud.AccountClassifier
import com.haio.bypass.network.haiocloud.AccountCategory
import com.haio.bypass.network.haiocloud.HaioGateAccount
import com.haio.bypass.network.haiocloud.HaioGatePackage
import com.haio.bypass.network.haiocloud.PendingPurchase
import com.haio.bypass.network.haiocloud.PendingStatus
import com.haio.bypass.network.haiocloud.PortalContainer
import com.haio.bypass.network.haiocloud.PortalException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class HaioGateViewModel(private val container: PortalContainer) : ViewModel() {

    data class UiState(
        val loading: Boolean = false,
        val refreshing: Boolean = false,
        val accounts: List<HaioGateAccount> = emptyList(),
        val packages: List<HaioGatePackage> = emptyList(),
        val error: String? = null,
        val notice: String? = null,
        val pending: PendingPurchase? = null,
        val pendingStatus: PendingStatus? = null,
        val pendingBusy: Boolean = false,
        val paymentUrl: String? = null,
        val activeAccountId: String? = null,
        val applyingAccountId: String? = null
    ) {
        val activeAccounts: List<HaioGateAccount>
            get() = AccountClassifier.sortForDisplay(
                accounts.filter { it.category == AccountCategory.ACTIVE },
                AccountCategory.ACTIVE
            )

        val expiredAccounts: List<HaioGateAccount>
            get() = AccountClassifier.sortForDisplay(
                accounts.filter { it.category == AccountCategory.EXPIRED },
                AccountCategory.EXPIRED
            )

        val supportAccounts: List<HaioGateAccount>
            get() = AccountClassifier.sortForDisplay(
                accounts.filter { it.category == AccountCategory.SUPPORT },
                AccountCategory.SUPPORT
            )
    }

    private val _state = MutableStateFlow(
        UiState(activeAccountId = currentActiveAccountId())
    )
    val state: StateFlow<UiState> = _state.asStateFlow()

    /** The account whose credential is actually stored in [AppConfig]. */
    private fun currentActiveAccountId(): String? {
        if (container.prefs.activeConfigSource != HaioPrefs.SOURCE_HAIOGATE) return null
        val config = container.configManager.getConfig()
        if (config.trojanConfig == null) return null
        return config.appliedAccountId
    }

    /**
     * Backfills [AppConfig.appliedAccountId] for installs that stored their
     * credential before that field existed, but only after proving the stored
     * credential really belongs to the account the old preference pointed at.
     * A mismatch (the ticket 4a4cc952 state: new plan marked active while the
     * old key was still in the config) drops the stale marker, so the plan is
     * no longer shown as active and can be re-applied in one tap.
     */
    private suspend fun reconcileActiveAccount(accounts: List<HaioGateAccount>) {
        val config = container.configManager.getConfig()
        if (config.appliedAccountId != null) return
        if (container.prefs.activeConfigSource != HaioPrefs.SOURCE_HAIOGATE) return
        val candidateId = container.prefs.haiogateAccountId ?: return
        val candidate = accounts.firstOrNull { it.id == candidateId } ?: return
        if (candidate.category != AccountCategory.ACTIVE) {
            container.prefs.haiogateAccountId = null
            return
        }
        val matches = try {
            val detail = container.haioGate.account(candidateId)
            if (detail.isDeviceLocked) {
                val identity = container.deviceIdentity.findForMember(candidateId, null)
                identity != null &&
                    identity.fingerprint.equals(config.deviceIdentityId, ignoreCase = true)
            } else {
                credentialMatches(config.trojanConfig?.password, detail.trojanUrl)
            }
        } catch (_: Throwable) {
            // Network failure must not throw away a possibly valid marker;
            // keep it and re-check on the next refresh.
            return
        }
        if (matches) {
            container.configManager.updateConfig { it.copy(appliedAccountId = candidateId) }
        } else {
            container.prefs.haiogateAccountId = null
        }
    }

    fun refresh() {
        if (!container.session.isLoggedIn) {
            _state.update {
                it.copy(
                    loading = false,
                    refreshing = false,
                    accounts = emptyList(),
                    packages = emptyList()
                )
            }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(loading = it.accounts.isEmpty(), refreshing = it.accounts.isNotEmpty(), error = null) }
            try {
                coroutineScope {
                    val accountsDeferred = async { container.haioGate.accounts() }
                    val packagesDeferred = async { container.haioGate.packages() }
                    val accounts = accountsDeferred.await()
                    val packages = packagesDeferred.await()
                    reconcileActiveAccount(accounts)
                    _state.update {
                        it.copy(
                            loading = false,
                            refreshing = false,
                            accounts = accounts,
                            packages = packages,
                            error = null,
                            activeAccountId = currentActiveAccountId()
                        )
                    }
                }
            } catch (throwable: Throwable) {
                _state.update {
                    it.copy(
                        loading = false,
                        refreshing = false,
                        error = portalMessage(throwable)
                    )
                }
            }
            loadPendingInternal(checkNow = false)
        }
    }

    /** Called on every resume: shows the pending banner and expires stale rows. */
    fun loadPending(checkNow: Boolean = false) {
        viewModelScope.launch { loadPendingInternal(checkNow) }
    }

    private suspend fun loadPendingInternal(checkNow: Boolean) {
        val stale = container.purchase.expireIfStale()
        if (stale != null) {
            _state.update {
                it.copy(
                    pending = null,
                    pendingStatus = PendingStatus.Expired(stale),
                    notice = "پرداخت قبلی منقضی شده است."
                )
            }
            return
        }
        val pending = container.purchase.currentPending()
        _state.update { it.copy(pending = pending) }
        if (pending != null && checkNow && container.session.isLoggedIn) {
            checkPending()
        }
    }

    fun checkPending() {
        val pending = container.purchase.currentPending()
        if (pending == null) {
            _state.update { it.copy(pending = null, pendingStatus = null) }
            return
        }
        if (_state.value.pendingBusy) return
        _state.update { it.copy(pendingBusy = true) }
        viewModelScope.launch {
            try {
                val result = container.purchase.checkPending()
                _state.update {
                    it.copy(
                        pendingBusy = false,
                        pending = container.purchase.currentPending(),
                        pendingStatus = result,
                        notice = when (result) {
                            is PendingStatus.Paid -> "پرداخت با موفقیت انجام شد."
                            is PendingStatus.Failed -> "پرداخت لغو شد."
                            is PendingStatus.Expired -> "پرداخت قبلی منقضی شده است."
                            else -> it.notice
                        }
                    )
                }
                if (result is PendingStatus.Paid) refresh()
            } catch (throwable: Throwable) {
                _state.update {
                    it.copy(pendingBusy = false, error = portalMessage(throwable))
                }
            }
        }
    }

    fun resumePayment() {
        if (_state.value.pendingBusy) return
        _state.update { it.copy(pendingBusy = true, error = null) }
        viewModelScope.launch {
            try {
                val url = container.purchase.resumePayment()
                container.purchase.markBrowserOpened()
                _state.update {
                    it.copy(pendingBusy = false, pending = container.purchase.currentPending(), paymentUrl = url)
                }
            } catch (exception: PortalException) {
                _state.update {
                    it.copy(pendingBusy = false, error = portalMessage(exception))
                }
            } catch (throwable: Throwable) {
                _state.update { it.copy(pendingBusy = false, error = portalMessage(throwable)) }
            }
        }
    }

    /**
     * Fetches the account's current `trojan_url`, validates it, and makes it
     * the active connection config. This is the one-tap switch between the
     * configs a logged-in customer owns.
     */
    fun applyConfig(accountId: String) {
        if (_state.value.applyingAccountId != null) return
        _state.update { it.copy(applyingAccountId = accountId, error = null) }
        viewModelScope.launch {
            try {
                val detail = container.haioGate.account(accountId)
                if (detail.isDeviceLocked) {
                    val identity = container.deviceIdentity.findForMember(accountId, null)
                    if (identity == null) {
                        _state.update {
                            it.copy(
                                applyingAccountId = null,
                                error = "این اکانت نیاز به ثبت دستگاه دارد. از «مدیریت کاربران» دستگاه این گوشی را ثبت کنید."
                            )
                        }
                        return@launch
                    }
                    container.deviceKeys.apply(identity)
                    _state.update {
                        it.copy(
                            applyingAccountId = null,
                            activeAccountId = accountId,
                            notice = "دستگاه ثبت‌شده «${detail.packageName ?: "هایو گیت"}» فعال شد. برای اتصال دکمه اتصال را بزنید."
                        )
                    }
                    return@launch
                }

                val url = detail.trojanUrl?.trim().orEmpty()
                val parsed = url.takeIf { it.isNotEmpty() }?.let { TrojanUrlParser.parse(it) }
                if (parsed == null) {
                    _state.update {
                        it.copy(
                            applyingAccountId = null,
                            error = "لینک اتصال این اکانت معتبر نیست. با پشتیبانی تماس بگیرید."
                        )
                    }
                    return@launch
                }
                container.configManager.updateConfig {
                    it.copy(
                        trojanUrl = url,
                        trojanConfig = parsed,
                        core = com.haio.bypass.config.AppConfig.CORE_XRAY,
                        deviceIdentityId = null,
                        appliedAccountId = accountId
                    )
                }
                container.prefs.activeConfigSource = HaioPrefs.SOURCE_HAIOGATE
                container.prefs.haiogateAccountId = accountId
                container.prefs.haiogateMemberId = null
                container.prefs.deviceFingerprint = null
                _state.update {
                    it.copy(
                        applyingAccountId = null,
                        activeAccountId = accountId,
                        notice = "کانفیگ «${detail.packageName ?: "هایو گیت"}» فعال شد. برای اتصال دکمه اتصال را بزنید."
                    )
                }
            } catch (throwable: Throwable) {
                _state.update {
                    it.copy(
                        applyingAccountId = null,
                        error = portalMessage(throwable)
                    )
                }
            }
        }
    }

    fun consumePaymentUrl() {
        _state.update { it.copy(paymentUrl = null) }
    }

    fun consumeNotice() {
        _state.update { it.copy(notice = null) }
    }

    fun clearError() {
        _state.update { it.copy(error = null) }
    }
}

/**
 * True when the credential stored in [AppConfig] is the one the panel serves
 * for this account. Used to decide whether a config written before
 * [AppConfig.appliedAccountId] existed may keep its "active" badge.
 */
internal fun credentialMatches(storedPassword: String?, remoteTrojanUrl: String?): Boolean {
    val remote = remoteTrojanUrl
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.let { TrojanUrlParser.parse(it)?.password }
        ?: return false
    return !storedPassword.isNullOrBlank() && storedPassword == remote
}

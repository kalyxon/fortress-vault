package com.fortress.vault.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.fortress.vault.core.PackageFreezer
import com.fortress.vault.core.PersistentVaultStore
import com.fortress.vault.core.VaultManager
import com.fortress.vault.core.ControlManager
import com.fortress.vault.core.SentinelController
import com.fortress.vault.core.WebProtectionManager
import com.fortress.vault.core.WebProtectionLockManager
import com.fortress.vault.core.AppTimeLimitManager
import com.fortress.vault.service.SentinelService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_DATE_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> {
                if (!AppTimeLimitManager.hasActiveWork(context)) return
                val pendingResult = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        AppTimeLimitManager.enforce(context)
                        SentinelController.start(context)
                    } finally {
                        pendingResult.finish()
                    }
                }
                return
            }
            Intent.ACTION_BOOT_COMPLETED -> Unit
            else -> return
        }

        WebProtectionLockManager.reconcileExpired(context)
        WebProtectionManager.apply(context, force = true)
        ControlManager.apply(context)
        if (!VaultManager.isSealed(context) &&
            ControlManager.activeLocks(context).isEmpty() &&
            WebProtectionLockManager.activeLocks(context).isEmpty() &&
            !AppTimeLimitManager.hasActiveWork(context)
        ) return
        ControlManager.apply(context)
        val seals = PersistentVaultStore.read(context) ?: VaultManager.activeSeals(context)
        VaultManager.enforceDeviceOwnerRestrictions(context)
        PackageFreezer.freezeAll(context, seals.flatMap { it.packages }.toSet())

        SentinelController.start(context)

        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                VaultManager.verifyAndEnforce(context)
            } finally {
                pendingResult.finish()
            }
        }
    }
}

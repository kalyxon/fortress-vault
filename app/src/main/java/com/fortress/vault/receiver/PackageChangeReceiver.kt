package com.fortress.vault.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.util.Log
import androidx.work.ExistingWorkPolicy
import androidx.work.Data
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.fortress.vault.core.AppTimeLimitManager
import com.fortress.vault.core.PackageFreezer
import com.fortress.vault.core.SentinelController
import com.fortress.vault.core.VaultManager
import com.fortress.vault.core.ControlManager
import com.fortress.vault.core.DeviceControl
import com.fortress.vault.core.WebProtectionManager
import com.fortress.vault.service.PackageChangeReinforceWorker

class PackageChangeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        com.fortress.vault.ui.screens.AppRepository.invalidateCache()
        if (intent.action == ACTION_UNINSTALL_RESULT) {
            val packageName = intent.getStringExtra(EXTRA_PACKAGE_NAME) ?: return
            val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
            if (status != PackageInstaller.STATUS_SUCCESS) {
                Log.e(
                    "PackageChangeReceiver",
                    "Could not remove newly installed package $packageName: " +
                        (intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "status $status")
                )
            }
            return
        }

        val packageName = intent.data?.schemeSpecificPart ?: return
        val isTrackedApp = AppTimeLimitManager.limits(context)
            .any { it.packageName == packageName }
        val isTrackedPackageChange = when (intent.action) {
            Intent.ACTION_PACKAGE_ADDED, Intent.ACTION_PACKAGE_REPLACED,
            Intent.ACTION_PACKAGE_FULLY_REMOVED -> true
            Intent.ACTION_PACKAGE_REMOVED -> !intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
            else -> false
        }
        if (isTrackedApp && isTrackedPackageChange) {
            AppTimeLimitManager.enforce(context)
            if (AppTimeLimitManager.hasActiveWork(context)) {
                SentinelController.start(context)
            }
        }
        if (intent.action == Intent.ACTION_PACKAGE_ADDED || intent.action == Intent.ACTION_PACKAGE_REPLACED) {
            if (packageName == "com.android.chrome" || WebProtectionManager.isWebFilteringActive(context)) {
                WebProtectionManager.apply(context, force = true)
            }
        }
        val isNewInstall = intent.action == Intent.ACTION_PACKAGE_ADDED &&
            !intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
        val blocksNewApps = ControlManager.activeLocks(context).any {
            it.control == DeviceControl.APP_INSTALLS && ControlManager.remainingMillis(context, it) > 0
        }
        if (packageName != "com.android.chrome" &&
            WebProtectionManager.isChromeOnlyBlockedPackage(context, packageName)
        ) {
            Log.i("PackageChangeReceiver", "Chrome-only protection blocked new package $packageName")
            PackageFreezer.quarantineNewPackage(context, packageName)
            PackageFreezer.uninstallNewPackage(context, packageName)
            enqueueReinforcement(context, packageName)
        }
        val isSealedPackage = packageName in VaultManager.blockedPackages(context)
        if (!isSealedPackage && !(blocksNewApps && isNewInstall)) return

        if (isNewInstall && blocksNewApps) {
            Log.i("PackageChangeReceiver", "New app $packageName installed while app changes are blocked; suspending it")
        } else {
            Log.i("PackageChangeReceiver", "Package event ${intent.action} for sealed app $packageName; reapplying freeze")
        }

        val enforced = if (isNewInstall && blocksNewApps) {
            PackageFreezer.quarantineNewPackage(context, packageName)
        } else {
            PackageFreezer.freezeAll(context, setOf(packageName))
        }
        if (isNewInstall && blocksNewApps) {
            if (enforced) {
                ControlManager.rememberNewlyBlockedPackage(context, packageName)
            }
            PackageFreezer.uninstallNewPackage(context, packageName)
        }
        if (VaultManager.isSealed(context) || blocksNewApps) {
            SentinelController.start(context)
        }

        enqueueReinforcement(context, packageName)
    }

    private fun enqueueReinforcement(context: Context, packageName: String) {
        val workRequest = OneTimeWorkRequestBuilder<PackageChangeReinforceWorker>()
            .setInitialDelay(3, java.util.concurrent.TimeUnit.SECONDS)
            .setBackoffCriteria(
                androidx.work.BackoffPolicy.LINEAR,
                10,
                java.util.concurrent.TimeUnit.SECONDS
            )
            .setInputData(Data.Builder().putString(PackageChangeReinforceWorker.KEY_PACKAGE, packageName).build())
            .build()
        runCatching {
            WorkManager.getInstance(context).enqueueUniqueWork(
                "$REINFORCE_WORK_NAME:$packageName",
                ExistingWorkPolicy.REPLACE,
                workRequest
            )
        }
    }

    companion object {
        const val ACTION_UNINSTALL_RESULT = "com.fortress.vault.ACTION_UNINSTALL_RESULT"
        const val EXTRA_PACKAGE_NAME = "package_name"
        private const val REINFORCE_WORK_NAME = "fortress_package_change_reinforce"
    }
}

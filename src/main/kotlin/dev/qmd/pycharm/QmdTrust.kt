package dev.qmd.pycharm

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.project.Project

/**
 * Running chunks (or Quarto, which executes them too) runs code from the document. Like run configurations, this is
 * allowed only in trusted projects: a project opened in Safe Mode never executes anything.
 */
object QmdTrust {
    /** Tests only: the platform treats every project as trusted in unit-test mode. */
    @Volatile
    internal var overrideForTests: Boolean? = null

    fun isTrusted(project: Project): Boolean = overrideForTests ?: try {
        TrustedProjects.isProjectTrusted(project)
    } catch (_: Throwable) {
        true // API unavailable: fall back to the user-initiated execution model
    }

    /** Returns true when code may run; otherwise explains how to trust the project. */
    fun checkCanExecute(project: Project): Boolean {
        if (isTrusted(project)) return true
        NotificationGroupManager.getInstance().getNotificationGroup("Quarto QMD Runner")
            .createNotification(
                "Project is in Safe Mode",
                "QMD Editor runs Python code only in trusted projects. Trust the project (Safe Mode banner or " +
                    "File | Trust Project) and run again.",
                NotificationType.WARNING,
            )
            .notify(project)
        return false
    }
}
